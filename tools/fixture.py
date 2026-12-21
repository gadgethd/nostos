"""Offline, loopback-only integration peer for Nostos. Never forwards requests.

Use only with synthetic prompts. No audio, prompts, headers, or tool inputs are logged.
Supports the /demo/v1 prefix, including Realtime and audio. For voice, install
espeak-ng and ffmpeg. Only synthetic microphone samples should be used.
"""
import argparse
import asyncio
import base64
import io
import ipaddress
import json
import socket
import subprocess
import time
import wave
from collections import Counter

from aiohttp import web, WSMsgType

HOST = str(ipaddress.IPv4Address(socket.INADDR_LOOPBACK))
PREFIX = "/demo/v1"
COUNTS = Counter()
PANEL = {
    "title": "Three ways to the harbour",
    "markdown": (
        "The **garden path** has the best balance of shade and walking time.\n\n"
        "| Route | Time | Best for |\n|---|---|---|\n"
        "| Seafront | 18 min | Views |\n| Gardens | 24 min | Shade |\n| Old town | 32 min | Cafés |"
    ),
    "bars": [{"label": label, "value": length, "unit": "min"}
             for label, length in [("Gardens", 24), ("Seafront", 18), ("Old town", 32)]],
    "choices": [
        {"label": "Gardens", "value": "24 minutes", "detail": "Take the stone steps past the fountain for a quieter walk."},
        {"label": "Seafront", "value": "18 minutes", "detail": "A direct, level walk along the water. Very little shade."},
        {"label": "Old town", "value": "32 minutes", "detail": "Follow the lanes past the market and stop for coffee."},
    ],
}
CALC = {"operation": "multiply", "a": 6, "b": 7}


def event(name):
    COUNTS[name] += 1
    print(f"{time.monotonic():.3f} {name} {COUNTS[name]}", flush=True)


async def status(_):
    """Identify this fixture to the test driver and expose fixed, non-content counters only."""
    return web.json_response({"fixture": "nostos-local-v1", "counts": dict(COUNTS)})


@web.middleware
async def count_requests(request, handler):
    if handler is not status:
        # Include unexpected routes and methods, even if no registered handler accepts them.
        event("requests")
    return await handler(request)


def speech(text):
    # Test-only, offline synthesis. Neither process receives user commands.
    wav = subprocess.run(["espeak-ng", "-s", "138", "--stdout", "--stdin"],
                         input=text.encode(), timeout=8, capture_output=True, check=True).stdout
    return subprocess.run(["ffmpeg", "-nostdin", "-loglevel", "error", "-i", "pipe:0",
                           "-ac", "1", "-ar", "24000", "-f", "s16le", "pipe:1"],
                          input=wav, timeout=8, capture_output=True, check=True).stdout


async def models(_):
    event("catalog")
    return web.json_response({"data": [
        {"id": "Orion", "context_window": 32768, "reasoning": True,
         "reasoning_efforts": ["low", "medium", "high"],
         "supported_endpoints": ["/v1/chat/completions", "/v1/responses"],
         "capabilities": {"vision": True, "tools": True, "audio": False}, "gateway": {"loaded": True, "preferred": True}},
        {"id": "Cirrus", "mode": "chat", "context_window": 65536, "capabilities": {"vision": False, "tools": True}},
        {"id": "Listen", "task": "transcription"},
        {"id": "Sonata", "task": "speech", "preferred": True, "voices": ["Cove"]},
        {"id": "Synth", "task": "speech", "voices": ["Bay"]},
        {"id": "Call", "task": "realtime", "voices": ["Lark", "Wren"]},
    ]})


DIRECTORY = {
    "/audio/transcriptions/models": {"data": [{"id": "Listen"}]},
    "/audio/speech/models": {"models": ["Synth", "Sonata"]},
    "/audio/voices": {"voices": ["Cove", "Bay"]},
    "/realtime/models": {"data": [{"id": "Call", "voices": ["Lark", "Wren"]}]},
}


async def metadata(request):
    key = request.path[len(PREFIX):]
    event("directory" + key)
    return web.json_response(DIRECTORY[key])


async def inference(request):
    chat = request.path.endswith("/chat/completions")
    event("chat" if chat else "responses")
    data = await request.json()
    history = data["messages" if chat else "input"]
    limit = "max_tokens" if chat else "max_output_tokens"
    if data.get(limit) == 1 and not data["stream"] and history[0].get("content") == "Hi":
        expected = {"model": data["model"], "stream": False, limit: 1}
        if chat:
            expected["messages"] = [{"role": "user", "content": "Hi"}]
        else:
            expected.update(store=False, input=[{"role": "user", "content": "Hi", "type": "message"}])
        assert data == expected
        event("prewarm")
        return web.json_response({"choices": [{"message": {"content": "Hi"}, "finish_reason": "length"}]}
                                 if chat else {"status": "incomplete", "incomplete_details": {"reason": limit}, "output": []})
    last = history[-1]
    output = last.get("role") == "tool" if chat else last.get("type") == "function_call_output"
    prompt = str(last.get("content", "")).lower()
    tools = [f.get("function", f)["name"] for f in data.get("tools", [])]
    call = None
    if output:
        key = last["tool_call_id" if chat else "call_id"]
        value = last["content" if chat else "output"]
        if key.startswith("panel") and "displayed" in value:
            event("panel-returned")
            answer = "I’ve put the three routes on screen. Choose one to see the details."
        elif key.startswith("calc") and value == "42":
            event("calculator-returned")
            answer = "Six times seven is **42**."
        else:
            event("denial-returned")
            answer = "I did not run that tool."
    elif "selected option (data only)" in prompt:
        event("choice")
        answer = "I received the selected route with your message."
    elif "auth" in prompt:
        return web.json_response({"error": {"message": "No access"}}, status=401)
    elif "context-limit" in prompt:
        return web.json_response({"error": {"message": "context length exceeded"}}, status=400)
    elif ("compare" in prompt or "panel" in prompt or "routes" in prompt) and "show_panel" in tools:
        call = ("panel", "show_panel", PANEL)
    elif ("calculate" in prompt or "times" in prompt or "multiply" in prompt) and "calculator" in tools:
        call = ("calc", "calculator", CALC)
    elif "slow" in prompt:
        answer = "This streaming reply should be interrupted. " * 25
    elif "code" in prompt:
        answer = "A small **Kotlin** example:\n\n```kotlin\nval minutes = listOf(18, 24, 32)\nprintln(minutes.min())\n```\n\nThe fastest route takes **18 minutes**."
    elif data.get("response_format") or "text" in data:
        answer = json.dumps({"color": "blue"})
    elif isinstance(last.get("content"), list):
        answer = "The attachment reached the test server."
        event("attachment")
    elif "second" in prompt:
        answer = "The previous answer was forty two. Here is a longer sentence for testing interruption. " * 3
    else:
        answer = ("The water is calmest **just after sunrise**.\n\n"
                  "1. Start at the old quay.\n2. Follow the sea wall to the lighthouse.\n"
                  "3. Walk back through the gardens.\n\nAllow about **45 minutes** for the loop.")
    usage = {"prompt_tokens": 84, "completion_tokens": 26, "prompt_tokens_details": {"cached_tokens": 32},
             "completion_tokens_details": {"reasoning_tokens": 4}}
    resp_usage = {"input_tokens": 84, "output_tokens": 26, "input_tokens_details": {"cached_tokens": 32}}
    if not data.get("stream") and not call:
        return web.json_response({"choices": [{"message": {"content": answer}, "finish_reason": "stop"}], "usage": usage}
                                 if chat else {"output": [{"type": "message", "content": [{"type": "output_text", "text": answer}]}], "usage": resp_usage})
    stream = web.StreamResponse(headers={"Content-Type": "text/event-stream; charset=utf-8"})
    await stream.prepare(request)
    async def send(o):
        line = ("data: " + (o if isinstance(o, str) else json.dumps(o, ensure_ascii=False)) + "\r\n\r\n").encode()
        for chunk in (line[:3], line[3:19], line[19:]):
            if chunk:
                await stream.write(chunk)
                await asyncio.sleep(.001)

    try:
        if "malformed" in prompt:
            await send("{bad json")
            return stream
        if "empty" in prompt:
            await send("[DONE]")
            return stream
        if call:
            kind, name, args = call
            cid = kind + "-" + str(len(history))
            raw = json.dumps(args, ensure_ascii=False)
            item = {"type": "function_call", "call_id": cid, "name": name, "arguments": ""}
            if not chat:
                await send({"type": "response.output_item.added", "item": item, "output_index": 0})
            for i in range(0, len(raw), 9):
                piece = raw[i:i+9]
                part = {"index": 0, "function": {"arguments": piece}}
                if not i:
                    part.update(id=cid, type="function")
                    part["function"]["name"] = name
                await send({"choices": [{"delta": {"tool_calls": [part]}}]} if chat else
                           {"type": "response.function_call_arguments.delta", "output_index": 0, "delta": piece})
            if not chat:
                item["arguments"] = raw
                await send({"type": "response.output_item.done", "item": item, "output_index": 0})
        else:
            for i in range(0, len(answer), 4):
                await asyncio.sleep(.043)
                piece = answer[i:i+4]
                await send({"choices": [{"delta": {"content": piece}}]} if chat else
                           {"type": "response.output_text.delta", "delta": piece})
        if chat:
            await send({"choices": [{"delta": {}, "finish_reason": "tool_calls" if call else "stop"}]})
            await send({"choices": [], "usage": usage})
            await send("[DONE]")
        else:
            await send({"type": "response.completed", "response": {"status": "completed", "usage": resp_usage}})
        event("stream-done")
    except (ConnectionResetError, BrokenPipeError):
        event("client-closed")
    return stream


async def stt(request):
    """Deterministic transcript fixture. This function does not recognize speech."""
    multipart = await request.multipart()
    audio = await multipart.next()
    with wave.open(io.BytesIO(await audio.read()), "rb") as src:
        assert src.getframerate() == 24000 and src.getnchannels() == 1 and src.getsampwidth() == 2
        assert src.getnframes() >= 6000
        if any(src.readframes(src.getnframes())):
            event("non-silent-mic")
    event("transcribe")
    text = ("Calculate six times seven", "Compare the routes", "Second question")[(COUNTS["transcribe"] - 1) % 3]
    return web.json_response({"text": text})


async def tts(request):
    data = await request.json()
    assert data["input"] and len(data["input"]) < 2048
    event("synthesis")
    spoken = data["input"] if data["input"].startswith("May I ") else (
        "Six times seven is forty two." if "42" in data["input"] else "Here is your answer. " * 2)
    pcm = await asyncio.to_thread(speech, spoken)
    if data.get("response_format") == "pcm":
        return web.Response(body=pcm, content_type="audio/pcm")
    wav = io.BytesIO()
    with wave.open(wav, "wb") as out:
        out.setparams((1, 2, 24000, 0, "NONE", "not compressed"))
        out.writeframes(pcm)
    return web.Response(body=wav.getvalue(), content_type="audio/wav")


async def realtime(request):
    if request.query.get("model") == "Refused":
        event("ws-refused")
        return web.json_response({"error": {"message": "Route refused"}}, status=403)
    ws = web.WebSocketResponse(max_msg_size=1000000)
    await ws.prepare(request)
    event("ws-open")
    await ws.send_json({"type": "session.created", "session": {"type": "realtime"}})
    turn = 0
    response_count = 0
    n = 0
    tool = None
    returned = False
    audio_job = None
    session = {}
    async def send(t, **kwargs):
        await ws.send_json(dict(type=t, **kwargs))
    async def playback(rid, phrase):
        pcm = await asyncio.to_thread(speech, phrase)
        item_id = f"item-{rid}"
        await send("response.output_audio_transcript.delta", response_id=rid, item_id=item_id, delta=phrase)
        for offset in range(0, len(pcm), 4800):
            chunk = base64.b64encode(pcm[offset:offset+4800]).decode()
            await send("response.output_audio.delta", item_id=item_id, content_index=0, delta=chunk, response_id=rid)
            await asyncio.sleep(.045)
        await send("response.output_audio_transcript.done", response_id=rid, transcript=phrase)
        await send("response.done", response={"id": rid, "status": "completed", "output": []})
        event("ws-audio-complete")
    try:
        async for frame in ws:
            if frame.type != WSMsgType.TEXT:
                break
            j = frame.json()
            kind = j.get("type")
            if kind == "session.update":
                session = j["session"]
                assert session["audio"]["input"]["format"] == {"type": "audio/pcm", "rate": 24000}
                assert session["audio"]["input"]["turn_detection"] is None
                assert session["truncation"] == "disabled"
                await send("session.updated", session=session)
            elif kind == "input_audio_buffer.append":
                n += len(base64.b64decode(j["audio"]))
            elif kind == "input_audio_buffer.clear":
                n = 0
            elif kind == "input_audio_buffer.commit":
                assert n >= 12000
                n = 0
                turn += 1
                event("ws-turn")
                returned = False
                await send("input_audio_buffer.committed", item_id=f"u{turn}")
                phrase = "Calculate six times seven." if turn == 1 else "Compare three routes."
                await send("conversation.item.input_audio_transcription.completed", item_id=f"u{turn}", transcript=phrase)
            elif kind == "conversation.item.create":
                if j["item"]["type"] == "message":
                    assert j["item"]["role"] in ("user", "assistant")
                    event("ws-message")
                    continue
                assert j["item"]["type"] == "function_call_output" and j["item"]["call_id"] == tool
                assert not returned
                returned = True
                result = j["item"]["output"]
                if turn == 1:
                    if result == "42":
                        event("ws-calculator")
                    else:
                        assert "error" in result
                        event("ws-denied")
                else:
                    assert "displayed" in result
                    event("ws-panel")
            elif kind == "response.create":
                response_count += 1
                rid = f"r{response_count}"
                await send("response.created", response={"id": rid})
                name, args = ("calculator", CALC) if turn == 1 else ("show_panel", PANEL)
                if not returned and any(f["name"] == name for f in session["tools"]):
                    tool = f"call-{turn}"
                    item = {"type": "function_call", "call_id": tool, "name": name, "arguments": ""}
                    await send("response.output_item.added", response_id=rid, item=item)
                    raw = json.dumps(args)
                    for i in range(0, len(raw), 17):
                        await send("response.function_call_arguments.delta", response_id=rid, call_id=tool, delta=raw[i:i+17])
                    item["arguments"] = raw
                    await send("response.done", response={"id": rid, "status": "completed", "output": [item]})
                else:
                    text = "Six times seven is forty two." if turn == 1 else (
                        "Here are three routes to the harbour. You can explore the options on screen. "
                        "The walk through the gardens is a little longer, but there is more shade.")
                    audio_job = asyncio.create_task(playback(rid, text))
            elif kind == "response.cancel":
                if audio_job:
                    audio_job.cancel()
                event("ws-cancel")
            elif kind == "conversation.item.truncate":
                assert j["content_index"] == 0 and 0 <= j["audio_end_ms"] < 20000
                await send("conversation.item.truncated", item_id=j["item_id"])
                event("ws-truncated")
    finally:
        if audio_job:
            audio_job.cancel()
        event("ws-close")
    return ws


def application():
    app = web.Application(client_max_size=24_000_000, middlewares=[count_requests])
    app.router.add_get("/__nostos_fixture__", status)
    app.router.add_get(PREFIX + "/models", models)
    for path in DIRECTORY:
        app.router.add_get(PREFIX + path, metadata)
    app.router.add_post(PREFIX + "/chat/completions", inference)
    app.router.add_post(PREFIX + "/responses", inference)
    app.router.add_post(PREFIX + "/audio/transcriptions", stt)
    app.router.add_post(PREFIX + "/audio/speech", tts)
    app.router.add_get(PREFIX + "/realtime", realtime)
    return app


if __name__ == "__main__":
    args = argparse.ArgumentParser()
    args.add_argument("--port", type=int, default=8765)
    web.run_app(application(), host=HOST, port=args.parse_args().port, access_log=None, print=None)
