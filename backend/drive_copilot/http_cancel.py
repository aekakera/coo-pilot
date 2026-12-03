"""Cancel provider work when a completed HTTP request body loses its client."""

import asyncio


class ClientDisconnected(Exception):
    pass


async def connected(request, operation):
    async def wait_for_disconnect():
        while True:
            if (await request.receive())["type"] == "http.disconnect":
                return

    work = asyncio.create_task(operation)
    watching = asyncio.create_task(wait_for_disconnect())
    try:
        done, _ = await asyncio.wait((work, watching), return_when=asyncio.FIRST_COMPLETED)
        if work in done:
            return await work
        raise ClientDisconnected
    finally:
        for task in (work, watching):
            if not task.done():
                task.cancel()
        await asyncio.gather(work, watching, return_exceptions=True)
