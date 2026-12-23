import time
import unittest
import uuid

import test_desktop_control as fixtures
from desktop_video import VideoBroker


OFFER = "v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\na=recvonly\r\n"


class DisplayLeaseTests(unittest.TestCase):
    def setUp(self):
        self.env = fixtures.DesktopControlTests()
        self.env.setUp()
        self.addCleanup(self.env.tearDown)
        self.auth = self.env.authorize()
        self.client = self.env.client
        self.clock = self.env.clock
        self.replies = []
        self.broker = VideoBroker(
            authorize=lambda item: self.env.manager.video_display(self.client, item.authorization, item.session),
            deliver=lambda item, payload: self.replies.append((item.stream, payload)) is None,
            binding=lambda client: client["identity_fingerprint"],
            clock=self.clock,
        )
        self.offer = dict(
            op="offer", stream_id=str(uuid.uuid4()), authorization_id=self.auth["authorization_id"],
            desktop_session_id=self.auth["desktop_session_id"], fps=30, sdp=OFFER,
            sent_at=int(time.time() * 1000),
        )
        self.assertFalse(self.broker.available())
        self.assertEqual([], self.poll())
        self.assertTrue(self.broker.available())

    def poll(self):
        return self.broker.poll(wait=0)

    def send(self, **options):
        self.broker.signal({**self.offer, **options}, self.client)

    def answer(self):
        return self.broker.reply(dict(id=self.offer["stream_id"], op="answer", sdp=OFFER.replace("recvonly", "sendonly")))

    def test_system_sound_is_opt_in_one_way_and_bound_to_offer(self):
        audio = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=recvonly\r\n"
        for flag, sdp in [(False, OFFER + audio), ("true", OFFER + audio), (True, OFFER),
                          (True, OFFER + audio + audio), (True, OFFER + audio.replace("recvonly", "sendrecv")),
                          (True, OFFER + audio.replace("a=recvonly", ""))]:
            self.send(system_audio=flag, sdp=sdp)
            self.assertEqual([], self.poll())
        self.send(system_audio=True, sdp=OFFER + audio)
        self.assertTrue(self.poll()[0]["system_audio"])
        self.assertFalse(self.answer())
        self.assertTrue(self.broker.reply(dict(id=self.offer["stream_id"], op="answer",
                                               sdp=(OFFER + audio).replace("recvonly", "sendonly"))))
        self.send(op="stop")
        self.assertEqual([], self.poll())

    def test_single_answer_heartbeat_and_stop(self):
        self.send()
        self.send()
        peers = self.poll()
        self.assertEqual(1, len(peers))
        self.assertEqual(self.env.surfaces.displays()[0]["bounds"], peers[0]["bounds"])
        self.assertTrue(self.answer())
        self.assertFalse(self.answer())
        self.assertEqual(1920, self.replies[0][1]["width"])
        self.assertEqual("", self.poll()[0]["sdp"])
        self.clock.value += 15
        self.send(op="keep")
        self.clock.value += 14
        self.assertEqual(1, len(self.poll()))
        self.send(op="stop", desktop_session_id="wrong")
        self.assertEqual(1, len(self.poll()))
        self.send(op="stop")
        self.send()
        self.assertEqual([], self.poll())
        self.assertEqual(0, self.env.screenshot_calls)

    def test_stop_overtaking_offer_during_reconnect(self):
        self.send(op="stop")
        self.send()
        self.assertEqual([], self.poll())

    def test_no_shared_stream_across_devices(self):
        self.send()
        self.broker.signal(self.offer, dict(self.client, client_route_id="second"))
        self.assertEqual(1, len(self.poll()))

    def test_new_stream_supersedes_old_answer(self):
        self.send()
        new_id = str(uuid.uuid4())
        self.send(stream_id=new_id)
        self.assertFalse(self.answer())
        self.send()
        self.assertEqual([new_id], [item["id"] for item in self.poll()])

    def test_no_lease_after_lock(self):
        self.send()
        self.assertTrue(self.poll())
        self.env.input.locked = True
        self.assertFalse(self.answer())
        self.assertEqual([], self.poll())
        self.assertEqual([], self.replies)

    def test_revoke_during_stream(self):
        self.send()
        self.assertTrue(self.answer())
        self.env.manager.revoke(self.auth["authorization_id"])
        self.send(op="keep")
        self.assertEqual([], self.poll())

    def test_no_revival_from_late_heartbeat(self):
        self.send()
        self.assertTrue(self.answer())
        self.clock.value += 23
        self.send(op="keep")
        self.assertFalse(self.broker.available())
        self.assertEqual([], self.poll())

    def test_changed_identity_or_session(self):
        self.send(desktop_session_id="wrong")
        self.assertEqual([], self.poll())
        self.client["identity_fingerprint"] = "b" * 64
        self.send(stream_id=str(uuid.uuid4()))
        self.assertEqual([], self.poll())

    def test_never_widen_selected_window_to_whole_screen(self):
        self.send()
        self.assertTrue(self.poll())
        result = self.env.manager.execute_request(
            self.env.request(self.auth, fixtures.WINDOW_ACTIVATE, {"window_id": "window:browser"}), self.client
        )
        self.assertEqual("succeeded", result["status"])
        self.assertEqual([], self.poll())

    def test_single_receive_only_track(self):
        for data in (
            dict(sdp=OFFER + "m=audio 9 UDP/TLS/RTP/SAVPF 98\r\n"),
            dict(sdp=OFFER + "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"),
            dict(sdp=OFFER + "a=sendrecv\r\n"), dict(sdp=OFFER.replace("TLS/", "")),
            dict(sdp=OFFER + "a" * 32768), dict(fps=31), dict(fps=True), dict(sent_at=0),
        ):
            with self.subTest(fields=list(data)):
                self.send(**data)
                self.assertEqual([], self.poll())
