package com.bic.cloud.worker.docker;

import com.bic.cloud.worker.dto.ContainerCreateRequest;
import com.bic.cloud.worker.dto.ContainerCreateResponse;
import com.bic.cloud.worker.exception.DockerOperationException;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class DockerContainerService {

    static final String LABEL_PROJECT = "bicloud.project";
    static final String LABEL_SERVICE = "bicloud.service";
    static final String LABEL_PORT    = "bicloud.port";
    static final String LABEL_MANAGED = "bicloud.managed";
    static final String LABEL_MANAGED_VALUE = "true";
    public static final String LABEL_INSTANCE_ID = "bicloud.instance_id";
    private static final int MIN_LOG_TAIL_LINES = 1;
    private static final int MAX_LOG_TAIL_LINES = 1000;

    private final DockerClient         dockerClient;
    private final DockerNetworkService dockerNetworkService;

    public ContainerCreateResponse createAndStart(ContainerCreateRequest req) throws InterruptedException {

        String networkName = DockerNetworkService.networkName(req.getProjectName());
        String networkId   = dockerNetworkService.ensureNetworkExists(req.getProjectName());

        pullImageIfMissing(req.getImageName());

        ExposedPort exposedPort = ExposedPort.tcp(req.getContainerPort());

        long memoryBytes = req.getMemoryLimitMb().longValue() * 1024 * 1024;

        // MemorySwap == Memory disables swap; otherwise Docker allows the same
        // amount again as swap and the container can use twice its limit.
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withMemory(memoryBytes)
                .withMemorySwap(memoryBytes)
                .withNanoCPUs(req.getCpuLimitMillicores().longValue() * 1_000_000L)
                .withCapDrop(Capability.ALL)
                .withCapAdd(
                    Capability.CHOWN,
                    Capability.SETUID,
                    Capability.SETGID,
                    Capability.NET_BIND_SERVICE
                )
                .withPidsLimit(100L);

        List<String> envList = req.getEnv() == null
                ? List.of()
                : req.getEnv().entrySet().stream()
                        .map(e -> e.getKey() + "=" + e.getValue())
                        .collect(Collectors.toList());

        if (req.getInstanceId() != null && !req.getInstanceId().isBlank()) {
            List<Container> existing = dockerClient.listContainersCmd()
                    .withShowAll(true)
                    .withLabelFilter(Map.of(LABEL_INSTANCE_ID, req.getInstanceId()))
                    .exec();

            if (!existing.isEmpty()) {
                Container match = existing.get(0);
                log.info("Found existing container {} for instanceId={}. Reusing.", match.getId(), req.getInstanceId());

                if (!"running".equalsIgnoreCase(match.getState())) {
                    try {
                        dockerClient.startContainerCmd(match.getId()).exec();
                    } catch (Exception e) {
                        log.warn("Failed to restart existing container {}: {}", match.getId(), e.getMessage());
                    }
                }

                InspectContainerResponse inspect = dockerClient.inspectContainerCmd(match.getId()).exec();
                String containerIp = extractContainerIp(inspect, networkName);

                return new ContainerCreateResponse(match.getId(), containerIp, "Container reused successfully");
            }
        }

        String safeProject  = sanitizeForDockerName(req.getProjectName(), "projectName");
        String safeService  = sanitizeForDockerName(req.getServiceName(), "serviceName");
        String uniqueSuffix = (req.getInstanceId() != null && !req.getInstanceId().isBlank())
                ? req.getInstanceId() : UUID.randomUUID().toString();
        String containerName = safeProject + "-" + safeService + "-" + uniqueSuffix;

        Map<String, String> labels = new HashMap<>();
        labels.put(LABEL_MANAGED,     LABEL_MANAGED_VALUE);
        labels.put(LABEL_PROJECT,     req.getProjectName());
        labels.put(LABEL_SERVICE,     req.getServiceName());
        labels.put(LABEL_PORT,        String.valueOf(req.getContainerPort()));
        if (req.getInstanceId() != null && !req.getInstanceId().isBlank()) {
            labels.put(LABEL_INSTANCE_ID, req.getInstanceId());
        }

        CreateContainerResponse created = dockerClient.createContainerCmd(req.getImageName())
                .withName(containerName)
                .withHostConfig(hostConfig)
                .withExposedPorts(exposedPort)
                .withEnv(envList)
                .withLabels(labels)
                .exec();

        String containerId = created.getId();

        try {
            dockerClient.connectToNetworkCmd()
                    .withContainerId(containerId)
                    .withNetworkId(networkId)
                    .withContainerNetwork(new ContainerNetwork()
                            .withAliases(List.of(req.getServiceName())))
                    .exec();

            if (req.isAllowInternet()) {
                String egressNetworkId = dockerNetworkService.ensureEgressNetworkExists(req.getProjectName());
                dockerClient.connectToNetworkCmd()
                        .withContainerId(containerId)
                        .withNetworkId(egressNetworkId)
                        .exec();
                log.info("Container {} attached to egress network (allowInternet=true)", containerName);
            }

            try {
                dockerClient.disconnectFromNetworkCmd()
                        .withNetworkId("bridge")
                        .withContainerId(containerId)
                        .withForce(false)
                        .exec();
            } catch (Exception e) {
                log.warn("Default bridge disconnect call failed for {}: {}. Verifying isolation.",
                        containerId, e.getMessage());
            }
            if (isConnectedToBridge(containerId)) {
                throw new IllegalStateException(
                        "Container still attached to the default bridge; refusing to start (would break network isolation)");
            }

            dockerClient.startContainerCmd(containerId).exec();

            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            String containerIp = extractContainerIp(inspect, networkName);

            log.info("Container started: name={} network={} internalIp={}",
                    containerName, networkName, containerIp);

            return new ContainerCreateResponse(containerId, containerIp,
                    "Container created & started successfully");

        } catch (RuntimeException e) {
            log.error("Container {} setup failed ({}). Cleaning up the half-created container.",
                    containerId, e.getMessage());
            try {
                dockerClient.removeContainerCmd(containerId).withForce(true).exec();
                log.info("Half-created container cleaned up: {}", containerId);
            } catch (Exception cleanupEx) {
                log.error("Could not clean up half-created container {}: {}", containerId, cleanupEx.getMessage());
            }
            throw new DockerOperationException(containerId, "create", e);
        }
    }

    private void pullImageIfMissing(String imageName) throws InterruptedException {
        try {
            dockerClient.inspectImageCmd(imageName).exec();
            log.debug("Image already present locally, skipping pull: {}", imageName);
            return;
        } catch (NotFoundException e) {
            // not local - fall through to pull
        }

        log.info("Pulling image: {}", imageName);
        var pull = dockerClient.pullImageCmd(imageName);
        if (!hasTagOrDigest(imageName)) {
            pull.withTag("latest");
        }
        boolean pulled = pull.start().awaitCompletion(10, TimeUnit.MINUTES);
        if (!pulled) {
            throw new DockerOperationException(imageName, "pull",
                    new RuntimeException("Image pull timed out: " + imageName));
        }
    }

    // without an explicit tag the Docker API pulls every tag of the repository
    static boolean hasTagOrDigest(String imageName) {
        if (imageName.contains("@")) {
            return true;
        }
        return imageName.indexOf(':', imageName.lastIndexOf('/') + 1) >= 0;
    }

    public void stopContainer(String containerId) {
        onManagedContainer(containerId, "stop",
                () -> dockerClient.stopContainerCmd(containerId).withTimeout(10).exec());
        log.info("Container stopped: {}", containerId);
    }

    public void restartContainer(String containerId) {
        onManagedContainer(containerId, "restart",
                () -> dockerClient.restartContainerCmd(containerId).withTimeout(10).exec());
        log.info("Container restarted: {}", containerId);
    }

    public void removeContainer(String containerId) {
        onManagedContainer(containerId, "remove",
                () -> dockerClient.removeContainerCmd(containerId).withForce(true).exec());
        log.info("Container removed: {}", containerId);
    }

    /** Without force, so Docker refuses if the container was started again meanwhile. */
    public void removeExitedContainer(String containerId) {
        onManagedContainer(containerId, "remove",
                () -> dockerClient.removeContainerCmd(containerId).exec());
        log.info("Exited container removed: {}", containerId);
    }

    public String getContainerLogs(String containerId, int tailLines) {
        int safeTailLines = clampLogTail(tailLines);
        return onManagedContainer(containerId, "logs", () -> {
            StringBuilder logs = new StringBuilder();
            dockerClient.logContainerCmd(containerId)
                    .withStdOut(true).withStdErr(true)
                    .withTail(safeTailLines).withTimestamps(true)
                    .exec(new com.github.dockerjava.api.async.ResultCallback.Adapter<Frame>() {
                        @Override public void onNext(Frame f) { logs.append(new String(f.getPayload())); }
                    })
                    .awaitCompletion(10, TimeUnit.SECONDS);
            return logs.toString();
        });
    }

    private <T> T onManagedContainer(String containerId, String operation, Callable<T> action) {
        try {
            Map<String, String> labels = dockerClient.inspectContainerCmd(containerId).exec().getConfig().getLabels();
            if (labels == null || !LABEL_MANAGED_VALUE.equals(labels.get(LABEL_MANAGED))) {
                throw new IllegalStateException("Container is not managed by BiCloud");
            }
            return action.call();
        } catch (Exception e) {
            throw new DockerOperationException(containerId, operation, e);
        }
    }

    private int clampLogTail(int tailLines) {
        return Math.min(Math.max(tailLines, MIN_LOG_TAIL_LINES), MAX_LOG_TAIL_LINES);
    }

    public List<Container> listManagedContainers() {
        return dockerClient.listContainersCmd()
                .withShowAll(true)
                .withLabelFilter(Map.of(LABEL_MANAGED, LABEL_MANAGED_VALUE))
                .exec();
    }

    public List<Container> listManagedRunningContainers() {
        return dockerClient.listContainersCmd()
                .withLabelFilter(Map.of(LABEL_MANAGED, LABEL_MANAGED_VALUE))
                .exec();
    }


    private String extractContainerIp(InspectContainerResponse inspect, String networkName) {
        var networks = inspect.getNetworkSettings().getNetworks();
        if (networks == null) return null;
        var net = networks.get(networkName);
        if (net == null) return null;
        String ip = net.getIpAddress();
        return (ip != null && !ip.isBlank()) ? ip : null;
    }

    private boolean isConnectedToBridge(String containerId) {
        try {
            var networks = dockerClient.inspectContainerCmd(containerId)
                    .exec().getNetworkSettings().getNetworks();
            return networks != null && networks.containsKey("bridge");
        } catch (Exception e) {
            // cannot verify isolation -> treat as unsafe (fail-closed)
            log.warn("Could not inspect networks for {} ({}); assuming still bridged.",
                    containerId, e.getMessage());
            return true;
        }
    }

    private static final Pattern DOCKER_NAME_PATTERN =
            Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.\\-]*$");

    private String sanitizeForDockerName(String value, String fieldName) {
        if (value == null || value.isBlank())
            throw new DockerOperationException(fieldName, "validate",
                    new IllegalArgumentException(fieldName + " must not be blank"));
        if (!DOCKER_NAME_PATTERN.matcher(value).matches())
            throw new DockerOperationException(value, "validate",
                    new IllegalArgumentException("Invalid value for '" + fieldName + "': '" + value + "'"));
        return value;
    }
}
