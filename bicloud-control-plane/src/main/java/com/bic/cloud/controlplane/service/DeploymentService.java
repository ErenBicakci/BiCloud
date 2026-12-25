package com.bic.cloud.controlplane.service;

import com.bic.cloud.controlplane.client.WorkerHttpClient;
import com.bic.cloud.controlplane.dto.WorkerContainerCreateRequest;
import com.bic.cloud.controlplane.dto.WorkerContainerCreateResponse;
import com.bic.cloud.controlplane.mapper.WorkerRequestMapper;
import com.bic.cloud.controlplane.model.ContainerInstance;
import com.bic.cloud.controlplane.model.ProjectImage;
import com.bic.cloud.controlplane.model.WorkerNode;
import com.bic.cloud.controlplane.repository.ContainerInstanceRepository;
import com.bic.cloud.controlplane.repository.ProjectImageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Service
@RequiredArgsConstructor
public class DeploymentService {

    private final WorkerHttpClient workerHttpClient;
    private final WorkerRequestMapper workerRequestMapper;
    private final WorkerScoringService scoringService;
    private final ContainerInstanceRepository containerInstanceRepository;
    private final ProjectImageRepository projectImageRepository;
    private final ServiceDiscoveryService serviceDiscoveryService;
    private final GatewayNotificationService gatewayNotificationService;

    private static final Comparator<ContainerInstance> PENDING_FIRST =
            Comparator.comparing(ci -> ci.getStatus() != ContainerInstance.InstanceStatus.PENDING);

    private static final Comparator<ContainerInstance> NEWEST_FIRST =
            Comparator.comparing(ContainerInstance::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()));

    /**
     * Reconciliation state machine per service:
     * 0 = IDLE
     * 1 = RUNNING
     * 2 = RUNNING_AND_QUEUED
     */
    private final ConcurrentHashMap<Long, AtomicInteger> serviceReconcileStates = new ConcurrentHashMap<>();

    @Async("deploymentExecutor")
    public void deployAsync(Long imageId) {
        triggerReconciliation(imageId);
    }

    @Async("deploymentExecutor")
    public void scaleAsync(Long imageId, int newReplicas) {
        triggerReconciliation(imageId);
    }

    private void triggerReconciliation(Long imageId) {
        AtomicInteger state = serviceReconcileStates.computeIfAbsent(imageId, k -> new AtomicInteger(0));

        while (true) {
            int current = state.get();
            if (current == 0) {
                if (state.compareAndSet(0, 1)) {
                    break;
                }
            } else if (current == 1) {
                if (state.compareAndSet(1, 2)) {
                    log.info("[Async] Work already in flight for imageId={}. Queued for subsequent reconciliation.", imageId);
                    return;
                }
            } else {
                log.info("[Async] Subsequent reconciliation already queued for imageId={}.", imageId);
                return;
            }
        }

        try {
            while (true) {
                projectImageRepository.findByIdForDeployment(imageId).ifPresentOrElse(
                        this::reconcileService,
                        () -> log.warn("[Async] Reconcile skipped - image no longer exists: id={}", imageId));

                if (state.compareAndSet(1, 0)) {
                    break;
                } else {
                    state.set(1);
                }
            }
        } catch (Exception e) {
            log.error("[Async] Reconciliation failed for imageId={}", imageId, e);
            state.set(0);
        }
    }

    public void reconcileService(ProjectImage projectImage) {
        ProjectImage latest = projectImageRepository.findByIdForDeployment(projectImage.getId()).orElse(projectImage);
        int effectiveDesired = latest.isStoppedByUser() ? 0 : latest.getDesiredReplicas();
        if (effectiveDesired <= 0) {
            stopAndRemoveAll(latest);
            return;
        }
        scale(latest, effectiveDesired);
    }

    public void deploy(ProjectImage projectImage) {
        if (projectImage.isStoppedByUser()) {
            log.info("Service '{}' is stopped by user. Skipping deploy.", projectImage.getServiceName());
            return;
        }

        long aliveCount = containerInstanceRepository.countAlive(projectImage);

        int needed = projectImage.getDesiredReplicas() - (int) aliveCount;

        if (needed <= 0) {
            log.info("Service '{}' already has {}/{} RUNNING/PENDING containers. Skipping.",
                    projectImage.getServiceName(), aliveCount, projectImage.getDesiredReplicas());
            return;
        }

        log.info("Deploying {} new replica(s) for '{}' (current={}, desired={})",
                needed, projectImage.getServiceName(), aliveCount, projectImage.getDesiredReplicas());

        deployReplicas(projectImage, needed, (int) aliveCount);
    }

    public void scale(ProjectImage projectImage, int newReplicas) {

        long currentAlive = containerInstanceRepository.countAlive(projectImage);

        if (newReplicas > currentAlive) {
            int toAdd = newReplicas - (int) currentAlive;
            log.info("Scaling UP '{}': {} -> {} (+{} replicas)",
                    projectImage.getServiceName(), currentAlive, newReplicas, toAdd);
            deployReplicas(projectImage, toAdd, (int) currentAlive);

        } else if (newReplicas < currentAlive) {
            int toRemove = (int) currentAlive - newReplicas;
            log.info("Scaling DOWN '{}': {} -> {} (-{} replicas)",
                    projectImage.getServiceName(), currentAlive, newReplicas, toRemove);
            removeReplicas(projectImage, toRemove);

        } else {
            log.info("Service '{}' already at {} replicas. No action needed.",
                    projectImage.getServiceName(), newReplicas);
        }
    }

    public void undeployProject(Long projectId) {
        for (ProjectImage image : projectImageRepository.findByProject_Id(projectId)) {
            image.setStoppedByUser(true);
            projectImageRepository.save(image);
        }

        List<ContainerInstance> activeInstances = containerInstanceRepository.findActiveByProjectId(projectId);

        log.info("Undeploying {} active container(s) for project {}", activeInstances.size(), projectId);

        activeInstances.forEach(this::stopAndRemove);
    }

    private void deployReplicas(ProjectImage projectImage, int count, int startIndex) {

        int successCount = 0;
        int failureCount = 0;

        for (int i = 0; i < count; i++) {
            final int replicaIndex = startIndex + i;

            ProjectImage currentImage = projectImageRepository.findByIdForDeployment(projectImage.getId()).orElse(null);
            int effectiveDesired = currentImage != null && !currentImage.isStoppedByUser()
                    ? currentImage.getDesiredReplicas() : 0;

            if (currentImage == null || currentImage.isStoppedByUser()
                    || effectiveDesired <= containerInstanceRepository.countAlive(currentImage)) {
                log.info("[Deploy] Service '{}' deployment cancelled or target reached (stoppedByUser={}, desired={}). Aborting remaining replicas.",
                        projectImage.getServiceName(),
                        currentImage != null && currentImage.isStoppedByUser(),
                        effectiveDesired);
                break;
            }

            WorkerContainerCreateRequest request =
                    workerRequestMapper.toWorkerRequest(currentImage);

            int requiredCpuMillicores = request.getCpuLimitMillicores() != null
                    ? request.getCpuLimitMillicores() : 0;
            long requiredMemoryMb = request.getMemoryLimitMb() != null
                    ? request.getMemoryLimitMb() : 0;

            Optional<ContainerInstance> reserved = scoringService
                    .selectAndReserveWorker(currentImage, requiredCpuMillicores, requiredMemoryMb);

            if (reserved.isEmpty()) {
                log.warn("Insufficient cluster capacity to schedule replica {}/{} of '{}' (required: {}m CPU, {}MB RAM)",
                        replicaIndex + 1, currentImage.getDesiredReplicas(),
                        currentImage.getServiceName(), requiredCpuMillicores, requiredMemoryMb);
                failureCount++;
                break;
            }

            ContainerInstance instance = reserved.get();
            WorkerNode bestWorker = instance.getWorkerNode();

            request.setInstanceId(instance.getId().toString());

            String projectName = currentImage.getProject().getName();
            Map<String, String> mergedEnv = new HashMap<>(
                    request.getEnv() != null ? request.getEnv() : Map.of());
            mergedEnv.put("BICLOUD_MESH_BASE", serviceDiscoveryService.meshBaseUrl(projectName));
            request.setEnv(mergedEnv);

            log.info("Deploying replica {}/{} of '{}' to worker '{}' (id={})",
                    replicaIndex + 1, currentImage.getDesiredReplicas(),
                    currentImage.getServiceName(),
                    bestWorker.getWorkerName(), bestWorker.getId());

            try {
                WorkerContainerCreateResponse response =
                        workerHttpClient.createContainer(bestWorker, request);

                ProjectImage freshImage = projectImageRepository.findByIdForDeployment(projectImage.getId()).orElse(null);
                if (freshImage == null) {
                    // The instance row was deleted with the service, so there is
                    // nothing to update: only the container itself is left.
                    log.warn("[Deploy] Service '{}' was deleted while container was creating. Removing container {}.",
                            currentImage.getServiceName(), response.getContainerId());
                    discardCreatedContainer(bestWorker, response.getContainerId());
                    break;
                }

                if (freshImage.isStoppedByUser() || freshImage.getDesiredReplicas() <= 0) {
                    log.warn("[Deploy] Service '{}' was stopped while container was creating. Cleaning up container {} immediately.",
                            currentImage.getServiceName(), response.getContainerId());
                    instance.setDockerContainerId(response.getContainerId());
                    stopAndRemove(instance);
                    break;
                }

                Instant startedAt = Instant.now();
                if (!containerInstanceRepository.promoteToRunning(
                        instance.getId(), response.getContainerId(), response.getContainerIp(), startedAt)) {
                    log.warn("[Deploy] Reservation {} of '{}' was released while the container was being created. Removing container {}.",
                            instance.getId(), currentImage.getServiceName(), response.getContainerId());
                    discardCreatedContainer(bestWorker, response.getContainerId());
                    continue;
                }

                instance.setDockerContainerId(response.getContainerId());
                instance.setContainerIp(response.getContainerIp());
                instance.setStatus(ContainerInstance.InstanceStatus.RUNNING);
                instance.setStartedAt(startedAt);

                gatewayNotificationService.register(instance);

                successCount++;

                log.info("ContainerInstance saved: containerId={}, worker={}",
                        response.getContainerId(),
                        bestWorker.getWorkerName());

            } catch (Exception e) {
                log.error("Failed to deploy replica {}/{} of '{}' to worker '{}'",
                        replicaIndex + 1, currentImage.getDesiredReplicas(),
                        currentImage.getServiceName(),
                        bestWorker.getWorkerName(), e);

                containerInstanceRepository.transitionStatus(instance.getId(),
                        ContainerInstance.InstanceStatus.PENDING, ContainerInstance.InstanceStatus.FAILED);
                instance.setStatus(ContainerInstance.InstanceStatus.FAILED);
                failureCount++;
            }
        }

        updateBackoffCounters(projectImage, successCount, failureCount);
    }

    private void discardCreatedContainer(WorkerNode worker, String dockerContainerId) {
        if (dockerContainerId == null || dockerContainerId.isBlank()) {
            return;
        }
        try {
            workerHttpClient.stopAndRemoveContainer(worker, dockerContainerId);
        } catch (Exception e) {
            log.warn("[Deploy] Could not remove unclaimed container {} on worker {}: {}",
                    dockerContainerId, worker.getWorkerName(), e.getMessage());
        }
    }

    private void updateBackoffCounters(ProjectImage image, int successCount, int failureCount) {

        if (successCount + failureCount == 0) {
            return;
        }

        if (successCount > 0) {
            if (projectImageRepository.clearDeployFailures(image.getId()) > 0) {
                log.info("[Backoff] Service '{}' recovered - failure counter reset",
                        image.getServiceName());
            }
            return;
        }

        projectImageRepository.recordDeployFailure(image.getId(), Instant.now());

        int failures = projectImageRepository.findById(image.getId())
                .map(ProjectImage::getConsecutiveDeployFailures)
                .orElse(image.getConsecutiveDeployFailures() + 1);
        log.warn("[Backoff] Service '{}' deploy failed ({} consecutive failure(s))",
                image.getServiceName(), failures);
    }

    private void removeReplicas(ProjectImage projectImage, int count) {
        containerInstanceRepository.findAlive(projectImage).stream()
                .sorted(PENDING_FIRST.thenComparing(NEWEST_FIRST))
                .limit(count)
                .forEach(this::stopAndRemove);
    }

    public void stopAndRemoveAll(ProjectImage image) {
        List<ContainerInstance> active = containerInstanceRepository.findActive(image);
        if (!active.isEmpty()) {
            log.info("Removing {} active instance(s) of service '{}'.", active.size(), image.getServiceName());
            active.forEach(this::stopAndRemove);
        }
    }

    public void stopAndRemove(ContainerInstance instance) {
        stopInstance(instance, true);
    }

    public void stop(ContainerInstance instance) {
        stopInstance(instance, false);
    }

    private void stopInstance(ContainerInstance instance, boolean remove) {
        gatewayNotificationService.deregister(instance);

        instance.setStatus(ContainerInstance.InstanceStatus.STOPPING);
        containerInstanceRepository.save(instance);

        String dockerId = instance.getDockerContainerId();
        if (dockerId == null || dockerId.isBlank()) {
            instance.setStatus(ContainerInstance.InstanceStatus.STOPPED);
            containerInstanceRepository.save(instance);
            return;
        }

        try {
            if (remove) {
                workerHttpClient.stopAndRemoveContainer(instance.getWorkerNode(), dockerId);
            } else {
                workerHttpClient.stopContainer(instance.getWorkerNode(), dockerId);
            }

            log.info("Container {} {} on worker {}", dockerId, remove ? "stopped & removed" : "stopped",
                    instance.getWorkerNode().getWorkerName());

            instance.setStatus(ContainerInstance.InstanceStatus.STOPPED);
            containerInstanceRepository.save(instance);

        } catch (Exception e) {
            log.warn("Worker could not stop container {} (leaving in STOPPING for reconciler): {}",
                    dockerId, e.getMessage());
        }
    }
}
