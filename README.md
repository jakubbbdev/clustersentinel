# Cluster Sentinel

Lightweight Kotlin CLI that talks directly to the Kubernetes API server to summarize cluster health, namespace activity and deployment drift. Ideal for quick status checks or as a foundation for a dedicated `kubectl` plugin.

## Features

- Automatically picks up credentials from `~/.kube/config` and the current context.
- Lists nodes with roles, readiness and kubelet versions.
- Audits all deployments for replica and generation drift.
- Aggregates pod workloads per namespace to highlight hotspots.
- Emits either a human-friendly terminal report or structured JSON.
- Optional watch mode for continuous monitoring.

## Requirements

- A reachable Kubernetes cluster (local kind or remote).
- `kubectl` with an active context.
- JDK 21 for local builds, or Docker when running the container image.

## Local Build & Run

```bash
./gradlew run --args="--watch --interval 20"
```

### CLI Options

- `-f, --format [text|json]` – choose the output format (default `text`).
- `-w, --watch` – enable watch mode.
- `-i, --interval <seconds>` – polling interval for watch mode (minimum 5, default 30).

```bash
./app/build/install/cluster-sentinel/bin/cluster-sentinel --format json
```

## Docker Image

```bash
docker build -t cluster-sentinel:latest .
```

Run with your local kubeconfig mounted:

```bash
docker run --rm \
  -v ~/.kube/config:/root/.kube/config:ro \
  cluster-sentinel:latest
```

For local kind clusters export an internal kubeconfig:

```bash
kind export kubeconfig --internal --kubeconfig ./kind-internal.conf
docker run --rm \
  --network kind \
  -v "$PWD/kind-internal.conf":/root/.kube/config:ro \
  cluster-sentinel:latest
```

## Switch Contexts

The tool respects your current context. To switch:

```bash
kubectl config use-context kind-kind
./gradlew run
```