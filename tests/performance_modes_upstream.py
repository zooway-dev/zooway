"""Read HTTP/1.1 messages and encode mock SSE frames for the capacity benchmark."""
import asyncio
import json
import time


class IncompleteChunkedBody(asyncio.IncompleteReadError):
    def __init__(self, body, waiting_for):
        super().__init__(bytes(body), None)
        self.waiting_for = waiting_for


async def timed_payload(reader, size, body, arrivals):
    # One HTTP chunk can contain several SSE events and arrive in several socket reads.
    # Timestamp available bytes before decoding, including a partial HTTP chunk.
    while size:
        part = await reader.read(size)
        if not part:
            raise asyncio.IncompleteReadError(bytes(body), len(body) + size)
        now = time.monotonic()
        body.extend(part)
        arrivals.append((len(body), now))
        size -= len(part)


async def read_body(reader, headers, *, arrivals=None):
    if headers.get(b"transfer-encoding", b"").lower() != b"chunked":
        length = int(headers.get(b"content-length", 0))
        if arrivals is None:
            return await reader.readexactly(length)
        body = bytearray()
        if length < 0:
            raise ValueError("Negative content length")
        await timed_payload(reader, length, body, arrivals)
        return bytes(body)
    body = bytearray()
    while True:
        header = await reader.readline()
        if not header.endswith(b"\r\n"):
            raise IncompleteChunkedBody(body, "chunk_size")
        size = int(header.split(b";", 1)[0].strip(), 16)
        if size == 0:
            break
        if arrivals is None:
            body.extend(await reader.readexactly(size))
            assert await reader.readexactly(2) == b"\r\n"
        else:
            if size < 0:
                raise ValueError("Negative chunk length")
            await timed_payload(reader, size, body, arrivals)
            if await reader.readexactly(2) != b"\r\n":
                raise ValueError("Missing chunk-data CRLF")
    while True:
        trailer = await reader.readline()
        if trailer == b"\r\n":
            break
        if not trailer.endswith(b"\r\n"):
            raise IncompleteChunkedBody(body, "trailer_end")
    return bytes(body)


async def headers_of(reader):
    block = await reader.readuntil(b"\r\n\r\n")
    first, *lines = block[:-4].split(b"\r\n")
    return first, {k.lower(): v.strip() for k, v in (line.split(b":", 1) for line in lines)}


def frame(base, **fields):
    return b"data: " + json.dumps(dict(base, **fields), separators=(",", ":")).encode() + b"\n\n"
