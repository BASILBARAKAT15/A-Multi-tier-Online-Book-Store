# Lab 2 - performance results

Measured with `tests/Benchmark.java` against the full system (front-end, 2 catalog replicas, 2 order replicas). N = 300 requests per measurement, sequential client, times in milliseconds.

## 1. Response time with and without the cache

| Request | Cache | avg (ms) | p50 (ms) | p95 (ms) |
|---|---|---|---|---|
| query (GET /info/id) | off | 5.15 | 5.13 | 6.45 |
| query (GET /info/id) | on | 1.07 | 0.98 | 1.66 |
| buy (POST /purchase/id) | off | 27.70 | 27.39 | 33.51 |
| buy (POST /purchase/id) | on | 24.85 | 24.47 | 29.30 |

Caching makes a query **4.8x faster** (5.15 ms -> 1.07 ms, 79% less). Buy requests are writes and never use the cache: 27.70 ms without vs 24.85 ms with it (-2.85 ms, within measurement noise). The catalog replicas push the invalidation in BOTH runs (they do not know whether the cache is switched on), so this comparison shows that the cache itself does not slow writes down; a buy is dominated by the disk writes and the replica synchronisation.

Cache statistics after the cached runs: `{"enabled":true,"stats":{"size":0,"capacity":100,"hits":300,"misses":300,"invalidations":600}}`

## 2. Cache consistency and invalidation cost

- PASS buy: cached stock goes 99912 -> 99911 (no stale value)
- PASS price update through the front-end is seen on the next read
- PASS stock update sent to the BACKUP catalog replica is forwarded to the primary and seen by the next read
- PASS catalog replicas hold identical data after all the writes

| Operation | avg (ms) | p95 (ms) |
|---|---|---|
| query, cache hit | 1.19 | 1.56 |
| query, first read after an invalidation (miss) | 2.80 | 3.59 |

A miss costs 1.61 ms more than a hit (2.4x): that is the price of the catalog round-trip. Every write therefore costs one extra synchronous front-end call per replica that stores it (invalidate before the write, then again on the backup); on localhost this is a few ms and is part of the buy time in section 1.
