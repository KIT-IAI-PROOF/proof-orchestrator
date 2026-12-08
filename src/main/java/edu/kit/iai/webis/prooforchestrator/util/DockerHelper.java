/*
 * Copyright (c) 2025-2026
 * Karlsruhe Institute of Technology - Institute for Automation and Applied Informatics (IAI)
 */
package edu.kit.iai.webis.prooforchestrator.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.StringJoiner;
import java.util.function.Function;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Image;
import com.github.dockerjava.api.model.Volume;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientBuilder;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;

import edu.kit.iai.webis.prooforchestrator.config.OrchestrationConfig;
import edu.kit.iai.webis.proofutils.Colors;
import edu.kit.iai.webis.proofutils.LoggingHelper;
import edu.kit.iai.webis.proofutils.wrapper.Block;
import edu.kit.iai.webis.proofutils.wrapper.Workflow;
import edu.kit.iai.webis.proofutils.wrapper.Execution;

@Component
public class DockerHelper {

    private final OrchestrationConfig orchestrationConfig;

    @Value("${proof.volume:proof-files}")
    private String filesVolumeName;

    /**
     * the used spring processing profile
     */
    @Value("${spring.profiles.active:dev}")
    private String activeProfile;

    /**
     * the base path to the ConigManager. Default is 'http://proof-config-manager:8100'
     */
    @Value("${proof.config.worker.basePath:http://proof-config-manager:8100}")
    private String configBasePath;

    /**
     * the logging level for the workers.
     * This environment variable is passed on to the start of the worker docker containers
     */
	@Value("${proof.worker.logLevel:INFO}")
	private String workerLoggingLevel;

	/**
	 * the logging directory for the workers as provided by the users.
     * It can contain placeholders.
	 */
	@Value("${proof.worker.logging.directory:/tmp/proof/logs}")
	private String workerLoggingDir;
    
    /**
     * the rabbitmq host of the worker.
     * Default is the same as the orchestrator's host, but can be set differently
     */
    @Value("${spring.rabbitmq.worker.host:${spring.rabbitmq.host}}")
    private String workerRabbitHost;


	public DockerHelper(final OrchestrationConfig orchestrationConfig) {
		this.orchestrationConfig = orchestrationConfig;
	}

    /**
     * Get the logging directory for a worker based on the execution instance information.
     * If a placeholder is used in the configuration, it is replaced.
     * @param execution Execution instace.
     * @return the workerLoggingDir with replaced placeholder
     */
    private String getWorkerLogDir(Execution execution) {
        LoggingHelper.debug().log("Input:\nworkerLogDir: %s,\nLabel: %s,\nID: %s", this.workerLoggingDir, execution.getName(), execution.getId());
        Function<String, String> getPropertyOrNull = property -> (property == null ? "null" : property);
        String label = getPropertyOrNull.apply(execution.getName());
//        label = label.replaceAll("[^a-zA-Z0-9]", "_");
        String id = getPropertyOrNull.apply(execution.getId());
        String replaced = this.workerLoggingDir.replace(StringTemplates.PLACEHOLDER_EXECUTION_LABEL, label).
            replace(StringTemplates.PLACEHOLDER_EXECUTION_ID, id);
        LoggingHelper.debug().log("Formatted workerLoggingDir: %s", replaced);
        return replaced;
    }

	/**
	 * get the environment variables for the start of a worker docker container
	 * @param workflow the id of the workflow
	 * @param block the (worker) block to be started in a container
	 * @param executionId the execution id to refer to
	 * @return the environment variables as a String list
	 */
    public List<String> getWorkerEnvVars(Workflow workflow, Block block, String executionId, String workerLogDir) {
        List<String> envVars = new ArrayList<>();
        envVars.add("proof.worker.workflow.uuid=" + workflow.getId());
        envVars.add("proof.worker.block.uuid=" + block.getId());
        envVars.add("proof.worker.block.id=" + block.getIndex());
        envVars.add("proof.worker.workflow.executionId=" + executionId);
        envVars.add("proof.config.basePath=" + this.configBasePath);
        envVars.add("spring.rabbitmq.host=" + this.workerRabbitHost);
        envVars.add("spring.profiles.active="+this.activeProfile);
        envVars.add("proof.workspace.directory="+this.orchestrationConfig.getWorkspaceDir());
        envVars.add("proof.attachments.directory="+this.orchestrationConfig.getAttachmentsDir());
        envVars.add("proof.userdata.directory="+this.orchestrationConfig.getUserdataDir());
        envVars.add("proof.worker.logging.logLevel=" + this.workerLoggingLevel);
        envVars.add("proof.worker.logging.directory=" + workerLogDir);
        envVars.add("app.name=" + block.getId());
        
        // Add input timeout configuration from workflow step-based configuration
        if (workflow.getStepBasedConfig() != null) {
            Long inputTimeout = workflow.getStepBasedConfig().getInputTimeout();
            if (inputTimeout != null && inputTimeout > 0) {
                LoggingHelper.debug().log("Using input timeout for worker '%s (Index: %d)': %d s", block.getName(), block.getIndex(), inputTimeout);
                envVars.add("proof.worker.input.timeout=" + inputTimeout);
            }
        }
		// Overrides the classpath-bundled logback config with the one from the
		// proof-files volume (mounted from the host's data/logback directory), so
		// logging behaviour can be adjusted without rebuilding the orchestrator image.
		if ( this.orchestrationConfig.getWorkerLogbackFile() != null ) {
			envVars.add("logging.config=" + this.orchestrationConfig.getWorkerLogbackFile());
		}
		if (LoggingHelper.isLevelDebugOrTrace()) {
			StringJoiner sj = new StringJoiner("\n", "Used environment variables for worker container '"+block.getIndex()+"':\n", "\n" );
			envVars.forEach(e -> sj.add(e));
			LoggingHelper.debug().log(sj.toString());
		}
        return envVars;
    }

    /**
     * check the existence of an docker image to be started as a container. For all needed images that do not exist,
     * an error message is logged and <b>false</b> is returned.
     * @param workflow the workflow containing the blocks
     * @param imageList the list of all available docker images on the host system
     * @return true, if all needed images exist, false otherwise
     */
    private boolean checkImageExistence( Workflow workflow, List<Image> imageList ) {
    	final HashSet<String> imageNames = new HashSet<>();

    	imageList.forEach(img -> {
    		final String[] repoTags = img.getRepoTags();
    		if( repoTags != null && repoTags.length > 0) {
    			imageNames.addAll(List.of(repoTags));
    		}
    	});

    	List<Block> nonExImages = workflow.getBlocks().values().stream().filter(b -> (!imageNames.contains( b.getContainerImage()) )).toList();
    	if( nonExImages.size() > 0 ) {
    		nonExImages.forEach(b -> {
    			LoggingHelper.error().messageColor(Colors.ANSI_RED_BOLD).log("Container image %s not found!", b.getContainerImage());
    		});
    		LoggingHelper.info().messageColor(Colors.ANSI_RED_BOLD).log("Container image(s) not found, workflow not started, check your template configuration!");
    		return false;
    	}
    	return true;
    }

    /**
     * process a workflow execution based on docker containers
     * @param workflow the workflow and its blocks to be started as docker containers
     * @param execution the workflow execution instance
     */
    public void processDockerExecution(Workflow workflow, Execution execution) {
        try (DockerClient docker = DockerClientBuilder.getInstance()
                .withDockerHttpClient(new ApacheDockerHttpClient.Builder()
                        .dockerHost(DefaultDockerClientConfig.createDefaultConfigBuilder()
                                .build()
                                .getDockerHost())
                        .build())
                .build()) {

            ExecutorService executor = Executors.newFixedThreadPool(workflow.getBlocks().size());

            // Create the log directory for the workers to prevent errors when multiple workers try to create the same directory at the same time
            String workerLogDir = this.getWorkerLogDir(execution);
            Files.createDirectories(Path.of(workerLogDir));
            String workspaceDir = this.orchestrationConfig.getWorkspaceDir();

            LoggingHelper.info().log("Using volume '%s' with location '%s' and logging dir: '%s'", this.filesVolumeName, workspaceDir, workerLogDir);
            
            final String networkName = this.orchestrationConfig.getNetworkName();
            
            for (Block block : workflow.getBlocks().values()) {
                executor.submit(() -> {
                    String imageLocation = block.getContainerImage();
                    String name = block.getName().replaceAll("\\s", "") + "-" + block.getIndex();
                    LoggingHelper.info().log("Starting block '%s' as '%s' with image %s,   \tUUID=%s, index=(%d)", block.getName(), name, imageLocation, block.getId(), block.getIndex());

                    try {
                        docker.removeContainerCmd(name)
                                .withForce(true)
                                .exec();
                    } catch (Exception ignored) {

                    }
                    Bind pyFiles = new Bind(this.filesVolumeName, new Volume(workspaceDir));
                    try {
                    	HostConfig hostConfig = HostConfig.newHostConfig()
                    			.withNetworkMode(networkName)
                    			.withBinds(pyFiles)
                    			.withExtraHosts("host.docker.internal:host-gateway");
                        List<String> envVars = this.getWorkerEnvVars(workflow, block, execution.getId(), workerLogDir);
                        // Log the equivalent Docker CLI command for debugging
                        StringBuilder dockerCmd = new StringBuilder(StringTemplates.DOCKER_RUN_DETACH);
                        dockerCmd.append(" --name ").append(name);
                        dockerCmd.append(" --network ").append(networkName);
                        dockerCmd.append(" -v " + this.filesVolumeName + ":" + workspaceDir);
                        for (String envVar : envVars) {
                            dockerCmd.append(" -e \"").append(envVar).append("\"");
                        }
                        dockerCmd.append(" ").append(imageLocation);

                        CreateContainerResponse container;
                        try {

                            container = docker.createContainerCmd(imageLocation)
                                    .withHostConfig(hostConfig)
                                    .withName(name)
                                    .withEnv(envVars)
                                    .exec();
                        } catch (NotFoundException e) {
                            LoggingHelper.info().log("Image %s not found locally, pulling...", imageLocation);
                            try {
                                docker.pullImageCmd(imageLocation)
                                        .exec(new PullImageResultCallback() {
                                            @Override
                                            public void onError(Throwable throwable) {
                                                LoggingHelper.error().log(
                                                        "Failed to pull image %s: %s",
                                                        imageLocation,
                                                        throwable.getMessage()
                                                );
                                                super.onError(throwable);
                                            }
                                        }).awaitCompletion();
                            } catch (InterruptedException ie) {
                                LoggingHelper.warn().log("Pulling image %s was interrupted: %s", imageLocation, ie.getMessage());
                            } catch (DockerException de) {
                                LoggingHelper.error().log("Failed to pull image %s: %s", imageLocation, e.getMessage());
                            }

                            // Retry creating the container
                            try {
                                container = docker.createContainerCmd(imageLocation)
                                        .withHostConfig(hostConfig)
                                        .withName(name)
                                        .withEnv(envVars)
                                        .exec();
                            } catch (NotFoundException de) {
                                LoggingHelper.error().log("Container image %s could not be found after trying to pull. Reason: %s", imageLocation, de.getMessage());
                                LoggingHelper.error().log("Container could not be started.");
                                LoggingHelper.error().log("Equivalent Docker command (retry): %s", dockerCmd.toString());
                                return;
                            }
                        } catch (Exception e) {
                            LoggingHelper.error().log("Failed to create container %s: %s", name, e.getMessage());
                            LoggingHelper.error().log("Equivalent Docker command: %s", dockerCmd.toString());
                            throw e;
                        }
                        LoggingHelper.info().log("Container '%s' created", name);
                    	docker.startContainerCmd(container.getId()).exec();
                    	LoggingHelper.info().log("Container '%s' started", name);
					} catch (Exception e) {
                        LoggingHelper.error().log("Container image %s could not be started. Reason: %s", imageLocation, e.getMessage());
                    }
                });
            }

            executor.shutdown();
            try {
                boolean finished = executor.awaitTermination(1, TimeUnit.HOURS);
                if (!finished) {
                	LoggingHelper.error().log("Timeout: some containers did not finish in time.");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LoggingHelper.error().log("Execution interrupted.");
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

}
