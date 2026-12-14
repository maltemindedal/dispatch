# Schedule and cancel

A job with a future `scheduledAt` waits as `SCHEDULED`. `DELETE` cancels a job that has not started, by deleting its row.

## Sub-features

- `schedule` returns `state` `SCHEDULED` for a future `scheduledAt`.
- `GET /jobs?status=SCHEDULED` lists the newer email before the image. Adding `type=resize-image` selects only the image. Pages with `limit=1` and offsets 0 and 1 return those IDs in order.
- `cancel` returns 204 for `DELETE /jobs/{id}`, and a later `GET` returns 404.

## How to get to it (user POV)

- Submit with `"scheduledAt":"2099-01-01T00:00:00Z"`, then `curl -X DELETE localhost:8080/jobs/<id>`.

## Driving it with verify.sh

Run `verify.sh launch`, `verify.sh submit` and `verify.sh lifecycle` with one run ID. Inspect `scheduled.body`, `selected.body`, `page-one.body` and `page-two.body`. After both deletes, `remaining.body` must be `[]`.

## Gotchas

- There is no CANCELLED state. A 404 after cancelling is the proof.
