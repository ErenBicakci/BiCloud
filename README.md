# BiCloud

[![CI](https://github.com/ErenBicakci/BiCloud/actions/workflows/ci.yml/badge.svg)](https://github.com/ErenBicakci/BiCloud/actions/workflows/ci.yml)

**A mini PaaS built from scratch: deploy Docker images, and BiCloud schedules,
routes, heals and autoscales them across your machines.**

Java 21 · Spring Boot 3.5 · Spring Cloud Gateway · docker-java · PostgreSQL ·
React 19

Graduation project at Sakarya University, advised by Prof. Dr. Ahmet Zengin.

> [!WARNING]
> Not a Kubernetes alternative: stateless HTTP services only, no persistent
> volumes. See [Limitations](#limitations).

![BiCloud dashboard](docs/screenshots/dashboard.png)

## Highlights

- **Resource-aware scheduler**: places replicas by live usage *and* reserved
  capacity, with soft anti-affinity that spreads replicas without hard rules.
- **Self-healing control loops**: reconciles desired vs. actual state, replaces
  dead containers, fails over from offline workers and stops crash loops.
- **CPU autoscaling**: smoothed over several samples, with cooldowns, so one
  spike never scales a service.
- **Multi-machine routing**: host-based ingress, gateway-to-gateway forwarding
  and an internal service mesh scoped to each project.
- **Tenant isolation**: every project gets its own internal Docker network, no
  internet by default; containers run with dropped capabilities, PID limits and
  hard memory limits (no swap).
- **Security**: JWT + BCrypt, roles, per-project ownership, rate limiting, API
  keys between components.
- **Dashboard**: live metrics, cluster topology map, log viewer, audit timeline
  and a `Ctrl+K` command palette.

## Architecture

```mermaid
flowchart LR
    U(("User")) --> FE["Dashboard<br/>React"]
    FE -->|JWT| CP["Control plane<br/>scheduling · healing · autoscaling"]
    CP <--> DB[("PostgreSQL")]
    C(("HTTP client")) -->|"Host: svc.project.bicloud.local"| G1

    subgraph M1["Machine 1"]
        G1["Gateway"] --> A1["containers"]
        W1["Worker agent"] -->|docker-java| A1
    end
    subgraph M2["Machine 2"]
        G2["Gateway"] --> A2["containers"]
        W2["Worker agent"] -->|docker-java| A2
    end

    CP <-->|"commands · heartbeats · snapshots"| W1 & W2
    CP -->|routes| G1 & G2
    G1 <-->|"mesh forwarding"| G2
```

| Component | Role |
| --- | --- |
| `bicloud-control-plane` | Source of truth in PostgreSQL. Makes scheduling, healing and autoscaling decisions. |
| `bicloud-worker` | Agent on every machine. Reports health and metrics, creates networks and containers. |
| `bicloud-gateway` | Per-machine proxy. Load-balances local replicas, forwards to other gateways, serves the mesh. |
| `bicloud-front-end` | React dashboard for users and admins. |

Application containers live only on their project's network. The gateway is
the one trusted container that joins every project network on its machine, so
cross-machine traffic always goes gateway → gateway.

## Screenshots

| Cluster topology | Project |
| --- | --- |
| ![Topology](docs/screenshots/topology.png) | ![Project](docs/screenshots/project.png) |
| **Service detail** | **Audit timeline** |
| ![Service](docs/screenshots/service.png) | ![Audit](docs/screenshots/audit.png) |

## How it works

<details>
<summary><b>Scheduling</b></summary>

```text
score = 0.5 * freeCpu% + 0.5 * freeMemory% - sameServicePenalty
```

- Capacity comes from the Docker daemon, so on Docker Desktop it is the VM's
  CPU and memory, not the host's.
- Usage is the more pessimistic of live usage and capacity reserved by
  `RUNNING`/`PENDING`/`STOPPING` replicas, so a burst of deploys cannot pile
  onto one machine before metrics catch up.
- The same-service penalty is 25 if the machine already runs one replica, and
  each further one adds half as much (25, 37.5, 43.75, ...): replicas spread,
  but can still share a machine when needed.
- Workers in maintenance or overloaded (CPU above 85% or memory above 90%) get
  no new replicas.

</details>

<details>
<summary><b>Autoscaling</b></summary>

Every 30 s each replica's CPU is normalized against its limit; decisions use
the average of the last 4 samples. Above target → +1 replica, below the
scale-down threshold → -1, each after its cooldown and within min/max. Nothing
changes while a replica is still `PENDING`.

</details>

<details>
<summary><b>Self-healing</b></summary>

No distributed transactions: periodic loops converge the system to the desired
state.

| Loop | Every | Does |
| --- | --- | --- |
| Worker health | 20 s | `OFFLINE` after 30 s without heartbeat; its containers `FAILED` after 60 s |
| Self-healing | 30 s | Replaces failed replicas, removes extras, fails `PENDING` > 20 min |
| Snapshots (worker) | 15 s | Full container list + metrics for reconciliation |
| Container health (worker) | 10 s | Reports exited containers so the gateway drops them at once; removes them after an hour |
| Route reconcile (gateway) | 30 s | Prunes routes to dead containers |

A service that fails 5 deploys in a row, or has 5 replicas started within the
last 5 minutes fail, enters a 5-minute cooldown instead of retrying forever.
"Reset Cooldown" in the dashboard retries immediately.

Until a dead replica is reported, the gateway covers for it: if no connection
opens within 2 s, the request goes to another replica on the same machine. A
request that was already sent is never repeated, as it may have been processed.

</details>

<details>
<summary><b>Networking</b></summary>

- `bicloud-{project}`: internal network, no internet. `bicloud-egress-{project}`
  is added only when an admin enables internet for a service.
- Containers are detached from Docker's default bridge before they start; if
  that cannot be confirmed, the worker refuses to start them.
- Mesh: each container gets `BICLOUD_MESH_BASE`, so `demo` can call
  `${BICLOUD_MESH_BASE}/payment/api/health`. The gateway derives the caller's
  project from its network and rejects cross-project calls.

</details>

## Quick start

Requires Java 21+ (`JAVA_HOME` must point to it), Docker with Compose, and
Node.js 20.19+.

```bash
# 1. Config: copy the examples, then fill them in as described below
cp .env.main-ubuntu.example .env          # or .env.main-windows.example
for m in control-plane worker gateway; do
  cp bicloud-$m/src/main/resources/application.properties{.example,}
done

# 2. PostgreSQL + gateway                   (or docker-compose.main-windows.yml)
(cd bicloud-gateway && ./mvnw package -DskipTests)
docker compose -f docker-compose.main-ubuntu.yml up --build -d

# 3. Control plane, worker, dashboard (one terminal each)
cd bicloud-control-plane && ./mvnw spring-boot:run
cd bicloud-worker && ./mvnw spring-boot:run
cd bicloud-front-end && npm install && npm run dev
```

Before step 2, edit `.env` and the control-plane and worker
`application.properties` (the gateway takes these values from `.env`):

- Replace every `CHANGE_ME` value; which ones must match is listed
  [below](#configuration).
- Replace `CONTROL_PLANE_IP` with this machine's LAN or Tailscale IP, not
  `localhost`: the gateway container has to reach the control plane too.
- On Linux, switch `docker.host` in the worker to the Unix socket.

Open <http://localhost:5173>, register, promote yourself, then sign in again:

```bash
docker exec bicloud-postgres psql -U postgres -d bicloud \
  -c "UPDATE bicloud_users SET role = 'ADMIN' WHERE username = '...';"
```

Create a project `demo`, add a service `web` (`nginx:alpine`, port 80) with
**Expose through gateway** turned on, deploy it and call it:

```bash
curl -H "Host: web.demo.bicloud.local" http://localhost:9000/
```

To open it in a browser, map the host name to the gateway machine in your
hosts file (`/etc/hosts` or `C:\Windows\System32\drivers\etc\hosts`):

```text
127.0.0.1  web.demo.bicloud.local
```

<details>
<summary><b>Adding more machines</b></summary>

Each extra machine runs a worker and its own gateway (no PostgreSQL):

```bash
cp .env.worker-ubuntu.example .env        # or .env.worker-windows.example
for m in worker gateway; do
  cp bicloud-$m/src/main/resources/application.properties{.example,}
done
(cd bicloud-gateway && ./mvnw package -DskipTests)
docker compose -f docker-compose.worker-ubuntu.yml up --build -d
cd bicloud-worker && ./mvnw spring-boot:run
```

Fill in the config as on the main machine and give every worker its own
`worker.name`: a new worker that registers with an existing name takes over that
worker's record.

All machines must reach each other over HTTP; a private network such as
Tailscale is enough.

</details>

<a id="configuration"></a>

<details>
<summary><b>Configuration values that must match</b></summary>

| Value | Where |
| --- | --- |
| DB password | `POSTGRES_PASSWORD` in `.env`, `spring.datasource.password` in the control plane |
| Worker key | `bicloud.api-key` in control plane and workers, `BICLOUD_CONTROL_PLANE_API_KEY` in every `.env` |
| Gateway key | `bicloud.gateway.api-key` in the control plane, `BICLOUD_GATEWAY_API_KEY` in every `.env` |
| JWT secret | `jwt.secret` in the control plane, at least 32 bytes |
| Docker host | `docker.host` in the worker: `npipe:////./pipe/docker_engine` (Windows) or `unix:///var/run/docker.sock` |

</details>

## Tests

```bash
(cd bicloud-control-plane && ./mvnw test)
(cd bicloud-worker && ./mvnw test)
(cd bicloud-gateway && ./mvnw test)
```

No configuration, database or Docker needed. CI runs them on every pull
request and push to `main`, together with the dashboard's lint and build.

Covers scheduling and anti-affinity, autoscaling, self-healing, reconciliation
against stale snapshots, deployment concurrency, JWT, rate limiting, security
rules, gateway and mesh routing.

## Limitations

> [!WARNING]
> BiCloud is **not a Kubernetes alternative** and is not meant for production
> workloads. It is a from-scratch implementation of the core ideas behind
> container platforms, built to learn and demonstrate how they work.

It runs **stateless HTTP services only**. Not supported:

- **Persistent volumes**: containers have no durable storage; data is lost
  when a replica is replaced.
- **Databases and other stateful services**: no StatefulSet equivalent, no
  stable identities or ordered rollout.
- **TCP/UDP routing**: the gateway only routes HTTP by `Host` header.
- **Rolling or blue/green deploys**: no gradual rollout or traffic shifting
  between versions.
- **Health probes**: no HTTP readiness/liveness checks; health means "the
  container is running".
- **TLS and DNS**: no certificate automation or public DNS records.
- **Private registries and secrets**: no registry credentials or encrypted
  secrets; configuration is plain environment variables.
- **Durable observability**: metrics are kept in memory only, and logs are read
  from Docker, so they are gone once an exited container is removed (after an
  hour, `worker.exited-container-retention`).
- **Failover across machines**: a gateway retries its local replicas only. If
  the last one on a machine dies, requests arriving there fail until it is
  reported.
- **High availability of the control plane**: it is a single instance with a
  single PostgreSQL database.
