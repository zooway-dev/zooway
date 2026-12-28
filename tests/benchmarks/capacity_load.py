"""Open-loop production SSE arrivals. Workers share a start time and never queue behind a client slot."""
import asyncio
import time

from gateway_burst_io import close_streams, single


async def open_loop(gateway,key, rate,seconds,max_inflight, *, raw_mock=False, start_at=None, verify_sse=False,
                    workload=None, offset=0):
    # Workers can open additional TCP streams when busy. An arrival never waits on a slot
    # before its planned timestamp; the client records any scheduling delay separately.
    idle = []
    jobs = set()
    failures = []
    now = time.time()
    start = now if start_at is None else start_at
    anchor = time.monotonic() + (start - now)
    rows = []
    async def arrive(index):
        planned = start + index/rate
        conn = idle.pop() if idle else None
        if conn and (conn[0].at_eof() or conn[1].is_closing()):
            await close_streams([conn])
            conn = None
        sent = time.monotonic()
        try:
            # The Gateway owns the 305 s deadline. A shorter synthetic timeout could cancel
            # a legitimate provider call and leave an unidentifiable debit in the fixture.
            prompt = offset + index if workload else "sustained"
            conn, row = await asyncio.wait_for(single(gateway,key,prompt,sent,conn,raw_mock,
                                                      verify_sse=verify_sse,workload=workload),310)
        except (asyncio.TimeoutError,OSError) as err:
            if conn:
                await close_streams([conn])
            row = dict(requestId="",status=0,error=type(err).__name__)
            conn = None
        good = row["status"] == 200 and not row["error"]
        observed=dict(id=row["requestId"],ok=good,error="" if good else row["error"] or str(row["status"]),
                      planned=planned,sent=start+sent-anchor,finished=start+time.monotonic()-anchor)
        if verify_sse and good:
            observed.update(finished=observed["sent"]+row["bodyMs"]/1000, bodyBytes=row["bodyBytes"])
        if workload:
            observed.update(ordinal=offset + index, queueMs=(sent - (anchor + index/rate)) * 1000)
            for name in ("sentMs", "headersMs", "ttftMs", "bodyMs", "bodyBytes"):
                if name in row:
                    observed[name] = row[name]
        if not good:
            observed["httpStatus"]=row["status"]
        rows.append(observed)
        if conn and conn[1]:
            if good:
                idle.append(conn)
            else:
                await close_streams([conn])
    def finished(task):
        jobs.discard(task)
        if not task.cancelled() and task.exception() is not None:
            failures.append(task.exception())
    try:
        for index in range(rate*seconds):
            if failures:
                raise failures[0]
            due = anchor + index/rate
            if due > time.monotonic():
                await asyncio.sleep(due-time.monotonic())
            if len(jobs) >= max_inflight:
                rows.append(dict(id="",ok=False,error="generator_inflight_limit",planned=start+index/rate,
                                 sent=None,finished=start+time.monotonic()-anchor))
                continue
            task = asyncio.create_task(arrive(index))
            jobs.add(task)
            task.add_done_callback(finished)
        draining = asyncio.gather(*jobs)
        while verify_sse and not draining.done():
            await asyncio.wait((draining,), timeout=20)
            if not draining.done():
                print(time.strftime("%H:%M:%S"), "arrival window ended; awaiting", workload or "SSE", len(jobs),
                      "completed", len(rows), "/", rate * seconds, flush=True)
        await draining
        if failures:
            raise failures[0]
        assert len(rows) == rate*seconds
        return start, rows
    finally:
        pending = list(jobs)
        for job in pending:
            job.cancel()
        await asyncio.gather(*pending,return_exceptions=True)
        await close_streams(idle)


def worker(port, key, rate, seconds, inflight, start, direct, workload=None, offset=0):
    return asyncio.run(open_loop(port, key, rate, seconds, inflight, raw_mock=direct, start_at=start, verify_sse=True,
                                 workload=workload, offset=offset))[1]


async def arrivals(pool, workers, port, key, rate, seconds, inflight, direct=False, workload=None):
    # All workers issue their own staggered share from one wall-clock origin.
    # Preserve request IDs so PostgreSQL can verify each debit after the load.
    workers = min(workers, rate, inflight)
    start = time.time() + 2
    loop = asyncio.get_running_loop()
    pending = [loop.run_in_executor(pool, worker, port, key,
                                    rate // workers + (i < rate % workers), seconds,
                                    inflight // workers + (i < inflight % workers), start + i / rate, direct,
                                    workload, (i * (rate // workers) + min(i, rate % workers)) * seconds)
               for i in range(workers)]
    rows = [r for part in await asyncio.gather(*pending) for r in part]
    assert len(rows) == rate * seconds
    if not direct and not workload:
        assert all(r.get("bodyBytes") == 501 for r in rows if r["ok"])
    return start, rows
