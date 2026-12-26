package com.bic.cloud.worker.scheduler;

import com.bic.cloud.worker.client.ControlPlaneHttpClient;
import com.bic.cloud.worker.config.WorkerStartup;
import com.bic.cloud.worker.docker.DockerContainerService;
import com.bic.cloud.worker.dto.ContainerStatusUpdateRequest;
import com.github.dockerjava.api.model.Container;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
@RequiredArgsConstructor
public class ContainerHealthScheduler {

    private final DockerContainerService dockerContainerService;
    private final ControlPlaneHttpClient controlPlaneClient;
    private final WorkerStartup workerStartup;

    /** Exited containers whose report the control plane accepted, with the time it did. */
    private final Map<String, Instant> reportedDeadContainers = new ConcurrentHashMap<>();

    /** Logs are read from Docker on demand, so a crash can only be examined until the container is removed. */
    @Value("${worker.exited-container-retention:1h}")
    private Duration exitedRetention;

    @Scheduled(fixedDelay = 10000)
    public void checkContainersHealth() {

        if (!workerStartup.isRegistered()) {
            return;
        }

        try {
            List<Container> containers = dockerContainerService.listManagedContainers();

            for (Container container : containers) {
                String containerId = container.getId();
                String state = container.getState();

                if ("exited".equalsIgnoreCase(state) || "dead".equalsIgnoreCase(state)) {
                    Instant reportedAt = reportedDeadContainers.get(containerId);
                    if (reportedAt == null) {
                        log.warn("Container {} is {}: names={}", containerId, state,
                                container.getNames() != null ? String.join(",", container.getNames()) : "unknown");

                        ContainerStatusUpdateRequest update = ContainerStatusUpdateRequest.builder()
                                .workerId(workerStartup.getWorkerId())
                                .dockerContainerId(containerId)
                                .status("FAILED")
                                .message("Container state: " + state)
                                .build();

                        // not delivered -> stays unreported and is sent again on the next check
                        if (controlPlaneClient.sendContainerStatusUpdate(update)) {
                            reportedDeadContainers.put(containerId, Instant.now());
                        }
                    } else if (!Instant.now().isBefore(reportedAt.plus(exitedRetention))) {
                        removeExited(containerId);
                    }
                } else if ("running".equalsIgnoreCase(state)) {
                    reportedDeadContainers.remove(containerId);
                }
            }

            reportedDeadContainers.keySet().retainAll(containers.stream().map(Container::getId).toList());

        } catch (Exception e) {
            log.error("Container health check failed", e);
        }
    }

    private void removeExited(String containerId) {
        try {
            dockerContainerService.removeExitedContainer(containerId);
        } catch (Exception e) {
            log.warn("Exited container {} could not be removed, trying again on the next check: {}",
                    containerId, e.getMessage());
        }
    }
}
