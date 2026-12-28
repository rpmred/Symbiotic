"""Loopback test peers for the Sophon gateway and LocAvatar signaling."""
import asyncio
import base64
import io
import json
import os
import wave
import numpy as np
from aiohttp import web, ClientSession, WSMsgType, FormData
from aiortc import RTCPeerConnection, RTCSessionDescription, RTCConfiguration, VideoStreamTrack, AudioStreamTrack

async def answer(samples):
    stream = io.BytesIO()
    with wave.open(stream, "wb") as wav:
        wav.setparams((1, 2, 16000, 0, "NONE", "NONE"))
        wav.writeframes((np.clip(np.frombuffer(samples, "<f4"), -1, 1) * 32767).astype("<i2").tobytes())
    async with ClientSession(raise_for_status=True) as client:
        form = FormData()
        form.add_field("file", stream.getvalue(), filename="voice.wav", content_type="audio/wav")
        form.add_field("model", "whisper-base")
        async with client.post("http://127.0.0.1:17493/v1/audio/transcriptions", data=form) as response:
            question = (await response.json())["text"]
        async with client.post("http://127.0.0.1:18575/v1/chat/completions", json={
            "model": "local", "temperature": 0, "max_tokens": 48,
            "messages": [{"role": "system", "content": "Answer the question in one short sentence."},
                         {"role": "user", "content": question}]
        }) as response:
            reply = (await response.json())["choices"][0]["message"]["content"]
        print(json.dumps({"heard": question, "answer": reply}), flush=True)
        async with client.post("http://127.0.0.1:17493/v1/audio/speech", json={
            "model": "tts-1", "input": reply, "voice": "kokoro:af_heart", "response_format": "wav",
        }) as response:
            with wave.open(io.BytesIO(await response.read()), "rb") as wav:
                assert wav.getframerate() == 24000
                return reply, wav.readframes(wav.getnframes())

async def send_reply(ws, reply, pcm):
    await ws.send_json({"type": "response.output_audio_transcript.delta", "delta": reply})
    for i in range(0, len(pcm), 4800):
        await ws.send_json({"type": "response.output_audio.delta", "sample_rate_hz": 24000,
                            "delta": base64.b64encode(pcm[i:i+4800]).decode()})
    await ws.send_json({"type": "response.done", "response": {"status": "completed"}})

async def engine(request):
    """Finite, paced utterances from the Android test, followed by a pause."""
    ws = web.WebSocketResponse()
    await ws.prepare(request)
    samples = bytearray()
    silence = 0
    while not ws.closed:
        try:
            msg = await ws.receive(timeout=0.7 if samples else None)
        except asyncio.TimeoutError:
            reply, pcm = await answer(samples)
            samples.clear()
            silence = 0
            await send_reply(ws, reply, pcm)
            continue
        if msg.type != WSMsgType.TEXT:
            break
        event = json.loads(msg.data)
        if event["type"] == "session.update":
            await ws.send_json({"type": "session.created"})
        elif event["type"] == "input_audio_buffer.append":
            data = base64.b64decode(event["audio"])
            if not any(data):
                if not samples:
                    continue
                silence += len(data)
                if silence >= 32000:
                    reply, pcm = await answer(samples)
                    samples.clear()
                    silence = 0
                    await send_reply(ws, reply, pcm)
                    continue
            else:
                silence = 0
            samples.extend(data)
            if len(samples) > 16000 * 4 * 30:
                break
    return ws

async def events(request):
    await asyncio.sleep(1)
    return web.json_response({"events": []})

async def status(request):
    return web.json_response({"phase": "ready", "video_engine": "webrtc-test", "languages": ["en"]})

async def portrait(request):
    part = await (await request.multipart()).next()
    if not part or part.name != "portrait" or not (await part.read()).startswith(b"\x89PNG"):
        raise web.HTTPBadRequest()
    return web.json_response({"phase": "loading"})

async def offer(request):
    payload = await request.json()
    if payload.get("language") != "en" or "m=video" not in payload["sdp"] or "m=audio" not in payload["sdp"]:
        raise web.HTTPBadRequest()
    peer = RTCPeerConnection(RTCConfiguration(iceServers=[]))
    @peer.on("connectionstatechange")
    async def close_failed():
        if peer.connectionState == "failed":
            await peer.close()
    await peer.setRemoteDescription(RTCSessionDescription(payload["sdp"], payload["type"]))
    peer.addTrack(VideoStreamTrack())
    peer.addTrack(AudioStreamTrack())
    await peer.setLocalDescription(await peer.createAnswer())
    asyncio.get_running_loop().call_later(35, lambda: asyncio.create_task(peer.close()))
    return web.json_response({"type": "answer", "sdp": peer.localDescription.sdp})

async def main():
    for port, routes in [
        (int(os.getenv("ENGINE_PORT", "18570")), [web.get("/v1/realtime", engine), web.get("/bridge/{key}/events", events)]),
        (int(os.getenv("AVATAR_PORT", "8894")), [web.get("/api/avatar-live/status", status), web.post("/api/avatar-live/portrait", portrait),
                web.post("/api/avatar-live/offer", offer)]),
    ]:
        app = web.Application()
        app.add_routes(routes)
        runner = web.AppRunner(app)
        await runner.setup()
        await web.TCPSite(runner, "127.0.0.1", port).start()
    await asyncio.Event().wait()

if __name__ == "__main__":
    asyncio.run(main())
