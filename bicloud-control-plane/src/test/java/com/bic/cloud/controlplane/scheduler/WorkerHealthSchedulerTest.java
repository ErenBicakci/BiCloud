package com.bic.cloud.controlplane.scheduler;

import com.bic.cloud.controlplane.model.ContainerInstance;
import com.bic.cloud.controlplane.model.ProjectImage;
import com.bic.cloud.controlplane.model.WorkerNode;
import com.bic.cloud.controlplane.model.WorkerState;
import com.bic.cloud.controlplane.model.WorkerState.NodeStatus;
import com.bic.cloud.controlplane.repository.ContainerInstanceRepository;
import com.bic.cloud.controlplane.repository.WorkerStateRepository;
import com.bic.cloud.controlplane.service.AuditService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class WorkerHealthSchedulerTest {

    @Mock private WorkerStateRepository stateRepository;
    @Mock private ContainerInstanceRepository containerInstanceRepository;
    @Mock private AuditService auditService;

    @InjectMocks private WorkerHealthScheduler scheduler;

    @Test
    @DisplayName("containers of a worker that dies during maintenance are failed so they get replaced")
    void silentMaintenanceWorkerFailsItsContainers() {
        WorkerState worker = silentWorker(NodeStatus.MAINTENANCE, 120);
        ContainerInstance replica = runningReplicaOn(worker);

        scheduler.detectOfflineWorkers();

        assertThat(replica.getStatus()).isEqualTo(ContainerInstance.InstanceStatus.FAILED);
        assertThat(worker.getStatus()).isEqualTo(NodeStatus.MAINTENANCE);
    }

    @Test
    @DisplayName("a worker silent for 30-60 s goes OFFLINE but keeps its containers for now")
    void shortSilenceOnlyMarksTheWorkerOffline() {
        WorkerState worker = silentWorker(NodeStatus.ACTIVE, 45);
        ContainerInstance replica = runningReplicaOn(worker);

        scheduler.detectOfflineWorkers();

        assertThat(worker.getStatus()).isEqualTo(NodeStatus.OFFLINE);
        assertThat(replica.getStatus()).isEqualTo(ContainerInstance.InstanceStatus.RUNNING);
    }

    private WorkerState silentWorker(NodeStatus status, long silentSeconds) {
        WorkerNode node = WorkerNode.builder().id(UUID.randomUUID()).workerName("worker-1").build();
        WorkerState state = WorkerState.builder()
                .worker(node)
                .status(status)
                .lastHeartbeat(Instant.now().minusSeconds(silentSeconds))
                .build();
        lenient().when(stateRepository.findByStatusAndLastHeartbeatBefore(any(), any())).thenAnswer(inv ->
                state.getStatus() == inv.getArgument(0)
                        && state.getLastHeartbeat().isBefore(inv.getArgument(1))
                        ? List.of(state) : List.of());
        return state;
    }

    private ContainerInstance runningReplicaOn(WorkerState worker) {
        ProjectImage image = new ProjectImage();
        image.setServiceName("web");
        ContainerInstance replica = ContainerInstance.builder()
                .id(UUID.randomUUID())
                .workerNode(worker.getWorker())
                .projectImage(image)
                .status(ContainerInstance.InstanceStatus.RUNNING)
                .build();
        lenient().when(containerInstanceRepository.findRunningByWorkerNodeId(worker.getWorker().getId()))
                .thenReturn(List.of(replica));
        return replica;
    }
}
