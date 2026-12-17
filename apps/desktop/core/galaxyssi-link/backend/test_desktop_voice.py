import json
import queue
import threading
from array import array
from types import SimpleNamespace
from unittest.mock import Mock

from fastapi import FastAPI, HTTPException
from fastapi.testclient import TestClient

from codex_realtime_voice import VoiceCalls
from desktop_loopback import endpoints, mono
from desktop_voice import DesktopVoiceServer, create_router, dispatch


def test_render_devices_only_and_pcm():
    devices = [{"index": 2, "name": "USB [Loopback]", "isLoopbackDevice": True,
                "defaultSampleRate": 48000, "maxInputChannels": 2},
               {"index": 3, "name": "Mic", "isLoopbackDevice": False}]
    api = SimpleNamespace(get_default_wasapi_loopback=lambda: devices[0],
                          get_loopback_device_info_generator=lambda: iter(devices))
    [(device, record)] = endpoints(api)
    assert record is devices[0] and device["name"] == "USB" and device["default"]
    devices[0]["name"] = "Different"
    assert next(endpoints(api))[0]["id"] != device["id"]
    assert array("h", mono(array("h", [8000, -4000, 2000, 9000]).tobytes(), 2)).tolist() == [2000, 5500]


class SyntheticServer:
    def __init__(self):
        self.signals = queue.SimpleQueue()
        self.finished = threading.Event()

    def negotiate(self, offer, cwd, **kwargs):
        self.options = kwargs
        self.signals.put(("sdp", {"sdp": "answer"}))

    def is_ready(self):
        return True

    def finish(self):
        self.finished.set()


def test_meeting_requests_both_languages_on_one_silent_realtime_session():
    server = DesktopVoiceServer.__new__(DesktopVoiceServer)
    server._ensure_started = Mock()
    server._request = Mock(side_effect=[{"thread": {"id": "live"}}, {}])
    server.negotiate("offer", "temporary", meeting=True, display=True, tasks=True)
    thread, live = server._request.call_args_list
    assert thread.args[0] == "thread/start" and "dynamicTools" not in thread.args[1]
    assert live.args[0] == "thread/realtime/start"
    params = live.args[1]
    assert params["threadId"] == "live" and params["outputModality"] == "audio" and params["version"] == "v3"
    assert params["transport"] == {"type": "webrtc", "sdp": "offer"}
    assert "ONLY with the translation" in params["prompt"]
    assert params["initialItems"][0] == {"role": "developer", "text": params["prompt"]}
    assert [item["role"] for item in params["initialItems"]] == ["developer", "user", "assistant"]
    assert params["clientManagedHandoffs"] and not params["delegationAckFiller"]


def test_two_sources_and_stale_stop_isolation():
    servers = []

    def factory():
        servers.append(SyntheticServer())
        return servers[-1]

    pool = VoiceCalls(factory)
    mic = dict(source="mic", id="a" * 32, op="start", mode="meeting",
               sdp="v=0\r\nm=audio 9\r\nm=application 9\r\n", agent_tasks=True)
    output = dict(mic, source="system", id="b" * 32)
    try:
        assert dispatch(dict(output, mode="voice"), pool)["error"] == "invalid"
        assert dispatch(dict(mic, sdp=mic["sdp"] + "m=video 9"), pool)["error"] == "invalid"
        for source in (mic, output):
            assert dispatch(source, pool) == {"sdp": "answer"}
            opts = servers[-1].options
            assert opts["meeting"] and not opts["tasks"] and not opts["display"]
        dispatch(dict(mic, op="stop", id="c" * 32), pool)
        assert dispatch(dict(mic, op="alive"), pool)["ok"]
        dispatch(dict(output, op="stop"), pool)
        assert dispatch(dict(output, op="alive"), pool)["error"] == "closed"
        assert dispatch(dict(mic, op="alive"), pool)["ok"]
        assert dispatch(dict(mic, op="translate", lines=[{"text": "Hi", "target": "fr"}]), pool)["error"] == "invalid"
        assert dispatch(dict(mic, op="translate", lines=[{"text": "Hi", "target": "zh"}]), pool)["error"] == "invalid"
    finally:
        pool.stop()
    assert all(s.finished.wait(2) for s in servers)


def test_translation_is_isolated_and_ordered():
    server = DesktopVoiceServer.__new__(DesktopVoiceServer)
    server._translation_lock = threading.Lock()
    server._caption_cwd = "temp"
    server.voice_thread = "speech"
    server.is_ready = lambda: True
    methods = []

    def request(method, args, timeout):
        methods.append(method)
        if method == "thread/start":
            assert args["ephemeral"] and args["sandbox"] == "read-only" and not args["environments"]
            assert args["config"]["web_search"] == "disabled"
            return {"thread": {"id": "caption"}}
        assert args["threadId"] == "caption"
        if method == "turn/start":
            server._handle_event({"method": "item/completed", "params": {"threadId": "caption",
                "item": {"type": "agentMessage", "text": json.dumps({"translations": ["你好", "Thanks"]})}}})
            server._handle_event({"method": "turn/completed", "params": {"threadId": "caption",
                "turn": {"status": "completed"}}})

    server._request = request
    assert server.translate([{"text": "Hello", "target": "zh"}, {"text": "谢谢", "target": "en"}]) == ["你好", "Thanks"]
    assert methods == ["thread/start", "turn/start", "thread/unsubscribe"]


def test_api_denies_unauthorized_signalling():
    def deny(request):
        raise HTTPException(403)
    app = FastAPI()
    app.include_router(create_router(deny))
    assert TestClient(app).post("/api/desktop-voice", json={}).status_code == 403
