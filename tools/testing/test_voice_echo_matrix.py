import unittest
from unittest.mock import patch

import voice_echo_matrix as trials


class EchoMatrixTests(unittest.TestCase):
    def trial(self, scenario="quiet", skip="", end=45000, second=None, **notes):
        tag = f"speaker-{scenario}-1"
        lines = ["0 start", "90 ready", "120 mic_on", "150 aec_on", "600 server_audio_commit",
                 "700 input_final", "400 input_pair", "920 reply_created", "1100 playback_on", "8000 playback_off", f"{end} end",
                 "gain 8000", "collected"]
        if second is True or (second is None and scenario != "quiet"):
            lines.extend(["8100 input_pair", "8500 server_audio_commit", "9000 input_final"])
        trace = "\n".join(tag + " " + line for line in lines if not skip or skip not in line)
        labels = dict(scenario_observed=True, setup=1, caption_clean=True, model_input_clean=True, no_self_reply=True)
        return trials.observe(tag, trace, {**labels, **notes})

    def test_unobserved_is_not_an_echo_free_trial(self):
        self.assertEqual("invalid", self.trial(skip="collected").verdict)
        self.assertEqual("invalid", self.trial(end=17999).verdict)
        self.assertEqual("unknown", self.trial(model_input_clean=None).verdict)
        self.assertEqual("unknown", self.trial(skip="server_audio_commit").verdict)
        self.assertEqual("unknown", self.trial("overlap", words_intact=True).verdict)
        self.assertEqual("passed", self.trial("overlap", words_intact=True, interrupted_promptly=True).verdict)
        self.assertTrue(self.trial(caption_clean=False, model_input_clean=None).reproduced)
        lost = self.trial("tail", words_intact=False)
        self.assertEqual("failed", lost.verdict)
        self.assertFalse(lost.reproduced)

    def test_first_instruction_cannot_supply_the_second_utterance(self):
        self.assertEqual("unknown", self.trial("overlap", second=False, words_intact=True,
                                               interrupted_promptly=True).verdict)
        self.assertEqual("unknown", self.trial("tail", skip="8100 input_pair", words_intact=True).verdict)
        self.assertEqual("unknown", self.trial(second=True).verdict)
        self.assertEqual("passed", self.trial("tail", words_intact=True).verdict)

    def test_do_not_pool_different_routes_or_volume_settings(self):
        def read(_, build, tag):
            if tag == "speaker-quiet-1":
                return self.trial(no_self_reply=build == "candidate")
            if tag == "speaker-quiet-2":
                return self.trial(setup=1 if build == "baseline" else 2)
            return trials.Observation("missing")
        with patch.object(trials, "read_trial", read):
            rows = trials.matrix(None)
        self.assertEqual(6, len(rows))
        self.assertEqual({"paired": 1, "baseline_echoes": 1, "candidate_echoes": 0}, rows[0]["comparable"])
        self.assertEqual(8, rows[0]["totals"]["candidate"]["missing"])
        self.assertEqual(10, rows[-1]["totals"]["baseline"]["missing"])
