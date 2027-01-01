import hashlib
import tempfile
import unittest
from unittest.mock import patch
from pathlib import Path

from codex_realtime_voice import VoiceCalls, Call
from private_voice_messages import Sources, PREFIX


class PrivateVoiceTests(unittest.TestCase):
    def setUp(self):
        self.manager = VoiceCalls()
        self.turn = PREFIX + "12345678-1234-1234-1234-123456789abc"
        self.call = Call("a" * 32, "key", private_enabled=True,
                         project_chat=hashlib.sha256(b"chat").hexdigest())
        self.manager.calls["phone"] = self.call

    def send(self, reply="", conversation="chat", binding="key", session="a" * 32):
        self.manager.receive("phone", binding, {"op": "private_message", "session_id": session,
            "message": {"conversation": conversation, "turn": self.turn, "question": "When?", "reply": reply}},
            self.fail, lambda: True)

    def test_exact_session_and_binding_and_no_replayed_downgrade(self):
        self.send(binding="other")
        self.send(session="b" * 32)
        self.send(conversation="other")
        self.assertFalse(self.call.private_messages)
        self.send()
        self.send("Friday")
        self.send()
        self.assertEqual(1, len(self.call.private_messages))
        message, sources = self.manager.private.read("phone", self.call, {})
        self.assertEqual("Friday", message["answer"])
        self.assertIsNone(sources)
        self.assertIsNone(self.manager.private.read("phone", self.call, {"index": -1}))
        self.call.private_enabled = False
        self.assertIsNone(self.manager.private.read("phone", self.call, {}))

    def test_attachment_only_preserves_empty_caption_and_reply_in_the_same_call(self):
        def deliver(marker, reply="", chat="chat"):
            self.manager.receive("phone", "key", {"op": "private_message", "session_id": self.call.key,
                "message": {"conversation": chat, "turn": self.turn, "question": "",
                            "attachment_only": marker, "reply": reply}}, self.fail, lambda: True)
        deliver(False)
        deliver("true")
        deliver(True, chat="other")
        self.assertFalse(self.call.private_messages)
        deliver(True)
        deliver(True, "110")
        self.assertEqual({"question": "", "answer": "110", "status": "answered"},
                         self.call.private_messages[self.turn])

    def test_only_bound_sources_and_no_changed_image(self):
        with tempfile.TemporaryDirectory() as root:
            file = Path(root) / "test.png"
            file.write_bytes(b"one")
            sources = Sources("agenda", ((file, hashlib.sha256(b"one").hexdigest(), 3, "image/png"),))
            self.manager.remember_private("phone", "key", "chat", self.turn, sources)
            self.send("Friday")
            self.assertIsNone(self.manager.private.read("another", self.call, {})[1])
            data = self.manager.private.read("phone", self.call, {})[1]
            self.assertEqual("inputImage", data.voice_items()[1]["type"])
            file.write_bytes(b"two")
            self.assertNotIn("inputImage", str(data.voice_items()))
            self.manager.stop("phone")
            self.assertFalse(self.manager.private.sources)

    def test_late_source_expiry_keeps_the_answer_and_never_loads_another_turn(self):
        self.send("Friday")
        with patch("private_voice_messages.time.monotonic", return_value=1):
            self.manager.remember_private("phone", "key", "chat", self.turn, Sources("old", ()))
        with patch("private_voice_messages.time.monotonic", return_value=3602):
            message, sources = self.manager.private.read("phone", self.call, {})
            self.assertEqual("Friday", message["answer"])
            self.assertIsNone(sources)

    def test_reading_the_wrong_attachments_is_not_a_fallback(self):
        from private_voice_messages import allowed_inputs
        display = {"name": "voice-display.txt", "mime_type": "text/plain", "transfer_id": "display"}
        image = {"name": "image.png", "mime_type": "image/png", "transfer_id": "image"}
        self.assertFalse(allowed_inputs(self.turn, [display, image], False))
        self.assertFalse(allowed_inputs(self.turn, [image, display], True))
        self.assertFalse(allowed_inputs(self.turn, [image, image, display], False))
        self.assertFalse(allowed_inputs("rtvoice-answer-other", [image, display], False))
        self.assertTrue(allowed_inputs(self.turn, [image, display], False))
