# Local benchmark

Run from the repository root with Java 21, Node.js 24, and Docker Compose.

```sh
docker compose up -d --wait mongo
npm --prefix frontend ci
npm --prefix frontend run build
./mvnw -B -ntp package -DskipTests
node benchmarks/run.mjs target/benchmark-local.json.gz
```

The script uses a disposable MongoDB database and a loopback HTTP receiver. It records individual request acknowledgments, delivery attempts, receiver calls and process resource samples. Use `gzip -dc target/benchmark-local.json.gz` to inspect the JSON.

## Results

The [raw run](results/m2-pro-v1.json.gz) used an Apple M2 Pro with 10 logical CPUs and 16 GiB RAM, a native ARM64 Docker VM with about 7.75 GiB RAM, MongoDB 8.0.38, Java 21.0.2 and Node 24.18.0. The artifact records the source revision and configuration.

**Ingestion** used three 600-event bursts of 1 KiB JSON requests with 16 concurrent clients and forwarding disabled. The median throughput was **2,398 events/s**, with a range of 2,057–2,647. The median per-run p95 HTTP acknowledgment latency was 9.54 ms. The median JVM CPU consumed per burst was 1.17 CPU seconds, and the median sampled peak RSS was 285 MiB. The benchmark raised the ingestion rate limit to expose storage and HTTP behavior.

**Delivery** used 240 already-queued events per run, three runs for each worker count and destination delay, and the same release time for all events in a batch. Throughput is measured from batch release to the final recorded completion. All values are medians of the three runs except the throughput ranges.

| Added receiver delay | Workers | Delivered/s (range) | p95 release to completion | p95 attempt | JVM CPU s/batch | Peak JVM RSS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 0 ms | 1 | 376 (296–382) | 612 ms | 3 ms | 1.17 | 260 MiB |
| 0 ms | 2 | 609 (543–637) | 378 ms | 3 ms | 1.16 | 262 MiB |
| 0 ms | 4 | 882 (759–945) | 263 ms | 4 ms | 1.26 | 265 MiB |
| 0 ms | 8 | 1,091 (930–1,212) | 213 ms | 9 ms | 1.37 | 273 MiB |
| 20 ms | 1 | 36.9 (36.3–37.0) | 6,195 ms | 28 ms | 2.37 | 266 MiB |
| 20 ms | 2 | 75.3 (74.3–75.6) | 3,030 ms | 27 ms | 1.88 | 262 MiB |
| 20 ms | 4 | 150.7 (137.4–151.4) | 1,517 ms | 27 ms | 1.75 | 258 MiB |
| 20 ms | 8 | 273.7 (273.7–277.1) | 848 ms | 28 ms | 1.82 | 275 MiB |

### Fault and coordination checks

- The receiver observed one request per event for all 5,760 deliveries in the fault-free batches. The separate MongoDB integration test gave one job to 24 simultaneous claimants and observed one successful claim.
- MongoDB returned the same due job with both plans. The collection scan examined 7,611 documents and the `delivery_due` index examined one key and one document. The reported times were 3 ms and 0 ms at MongoDB's millisecond resolution.
- The harness sent `SIGKILL` after the receiver read the first request but before a response. With a four-second lease, the job reached a recorded success about 4.14 seconds after the kill. It recorded an expired lease followed by successful delivery. Both HTTP requests carried the same idempotency key.
- A receiver returning HTTP 500 twice and then 204 recovered automatically. The observed gaps from each failed completion to the next attempt were 192 ms and 289 ms.

These are short, synthetic bursts on one machine. The latency profiles used loopback HTTP and MongoDB in a local Docker VM. They exclude wide-area networking, mixed payload sizes and simultaneous ingestion and forwarding. The 25 ms worker poll interval and the relaxed ingestion limit differ from the application defaults. JVM CPU excludes the receiver, MongoDB and Docker VM. RSS is sampled every 200 ms, and the resource window includes the time needed to release the batch and observe completion. The completion timestamps are recorded before the final journal acknowledgment. The results characterize this workload and machine.
