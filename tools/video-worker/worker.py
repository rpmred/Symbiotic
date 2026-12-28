"""Loopback JPEG video filter for Symbiotic. No identity or face model."""
import argparse
import asyncio
import io
from aiohttp import web, WSMsgType
from PIL import Image, ImageOps

FILTERS = {"invert": ImageOps.invert, "mirror": ImageOps.mirror, "grayscale": ImageOps.grayscale}
LIMIT = 4 * 1024 * 1024

def apply_filter(data, effect):
    with Image.open(io.BytesIO(data), formats=["JPEG"]) as image:
        if max(image.size) > 2048:
            raise ValueError("Frame too large")
        output = io.BytesIO()
        FILTERS[effect](image.convert("RGB")).save(output, "JPEG", quality=94)
        return output.getvalue()

def worker(effect):
    async def health(request):
        return web.json_response({"status": "ok", "engine": "pillow", "effect": effect})

    async def transform(request):
        if request.headers.get("Origin"):
            raise web.HTTPForbidden()
        ws = web.WebSocketResponse(max_msg_size=LIMIT, receive_timeout=30)
        await ws.prepare(request)
        async for message in ws:
            if message.type != WSMsgType.BINARY:
                await ws.close(code=1003, message=b"Binary JPEG required")
                break
            try:
                result = await asyncio.to_thread(apply_filter, message.data, effect)
            except (OSError, ValueError, Image.DecompressionBombError):
                await ws.close(code=1007, message=b"Invalid JPEG")
                break
            await ws.send_bytes(result)
        return ws

    app = web.Application()
    app.add_routes([web.get("/health", health), web.get("/ws/transform", transform)])
    return app

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--effect", choices=FILTERS, default="invert")
    parser.add_argument("--port", type=int, default=8900)
    args = parser.parse_args()
    web.run_app(worker(args.effect), host="127.0.0.1", port=args.port)
