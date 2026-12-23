# Ticket Rush on AWS: measured results, 23 December 2026

Region ap-northeast-1 (Tokyo). Application nodes t3.small behind an ALB, RDS db.t4g.micro single-AZ, k6 2.3.0 on a t3.small load generator in the same VPC. Image `ticket-demo@sha256:30661d86…f070`. All times UTC. Load generator CPU peaked at 13% or less in every run. Every run ended with reconciliation difference 0.

## 1. 300 buyers, 100 tickets (one node)

| Run | Holds | Sold out | 429 retries | Errors | P95 new hold |
|---|---|---|---|---|---|
| 03:47 (login window 60 s, request timeout 45 s) | 100 | 200 | 238 | 0 | 851.5 ms |
| 03:45 (default 20 s login window, 10 s timeout) | 100 | 139 | 176 | 61 | 1160.5 ms |

The 61 errors in the 03:45 run are HTTP 401 on the reservation call. They come from the login phase, not the reservation path: 300 simultaneous BCrypt logins on one 2-vCPU node took over 3 s each, 57 logins hit the 10 s client timeout and 4 returned 401. No ticket was oversold in either run.

## 2. On-sale spike: reactive scaling versus three nodes ready

`spike.js`, peak 150 requests/s held for 5 minutes, 8,000 tickets, half of the requests are reservations.

| Metric | Reactive (1 node at sale open) | Pre-scaled (3 nodes at sale open) |
|---|---|---|
| Holds | 7,998 of 8,000 attempts answered as held; reconciliation shows 8,000 held | 8,000 |
| P95 new hold | 817.5 ms | 35.8 ms |
| P95 read | 100.9 ms | 18.6 ms |
| HTTP 429 answers | 580 (1.30%) | 0 |
| Technical failures | 15 (0.07%) | 0 |
| Iterations k6 could not send | 2,745 | 0 |
| Share per node | 100% on one node | 33.3% each |

Reactive timeline: sale opened about 03:49:01. The target-tracking alarm (3 one-minute datapoints above 2,100 requests per target) went to ALARM at 03:54:52. Auto Scaling launched two instances at 03:55:00. All three targets were healthy at 03:57:04. The spike had ended at about 03:54:32, so the extra nodes arrived after the sale.

## 3. Node removal during 30 requests/s

| Case | What happened | Technical failures |
|---|---|---|
| Graceful (Auto Scaling terminate, 3 to 2 nodes) | Draining from 04:13:45, target removed by 04:14:10 (31 s after the request) | 0 of 7,267 requests |
| Abrupt (EC2 terminate, 2 nodes) | Terminated 04:17:59. ALB still listed the node healthy at 04:18:06 and dropped it by 04:18:31. Replacement launched 04:19:10 (71 s), in service 04:21:14 (3 min 15 s after the kill) | 223 requests (HTTP 502 or 504) between 04:18:00 and about 04:18:40 |

Second failure window in the abrupt run: at 04:20:26 the scale-in alarm fired (30 requests/s is below the target value) and Auto Scaling removed the only node that was healthy while the replacement was still starting. From 04:20:37 to 04:20:55 the ALB had no healthy target and 515 more requests failed with HTTP 502. Total for the run: 738 failed business requests (618 HTTP 502, 120 HTTP 504), 8.68%. Another 163 login requests returned 504 in the first window; k6 does not count logins as business requests.

## Files in this folder

- `cloudwatch-*.png`: the six dashboard charts for 03:40 to 04:25 UTC, rendered by CloudWatch (`get-metric-widget-image`). Axis times are UTC+8.

- `reactive-scale-out-timeline.txt`, `scale-in-graceful.txt`, `scale-in-abrupt.txt`: step records.
- k6 logs are kept in the S3 results bucket of the deployment.

## Deployment notes

- First `deploy.sh app` failed: the scaling policy was rejected with "Provided Target Groups may not be valid". The Auto Scaling service-linked role had been created 38 s earlier (first ASG in a new account). The retry succeeded with no template change.
- On the load generator, `results/` is owned by root and the k6 container runs as a non-root user, so k6 could not write results until the folder was made world-writable.
- `experiment-scale-in.sh` failed under bash 5.3 on macOS because `$mode，` was parsed as a variable name with a multi-byte character. Lines 51 and 76 now use `${…}`.
