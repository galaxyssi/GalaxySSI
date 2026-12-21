"""Remote display compression must not change other image transport budgets."""

import base64
from io import BytesIO
from random import Random
import unittest
from unittest.mock import patch

from PIL import Image, ImageDraw

from desktop_control import DesktopControlError, MAX_SCREENSHOT_BYTES, capture_desktop_screenshot
from desktop_screenshot_encoding import encode_desktop_screenshot
from image_transport import MAX_IMAGE_TRANSPORT_BYTES


class DesktopScreenshotBudgetTest(unittest.TestCase):
    def test_remote_budget_is_independent_of_agent_images(self):
        self.assertEqual(100_000, MAX_SCREENSHOT_BYTES)
        self.assertEqual(100_000, MAX_IMAGE_TRANSPORT_BYTES)

    def test_capture_keeps_valid_jpeg_and_original_coordinates_within_budget(self):
        plain = Image.new("RGB", (1280, 720), "white")
        gradient = Image.linear_gradient("L").resize((1920, 1080)).convert("RGB")
        for name, source in (("plain", plain), ("gradient", gradient)):
            try:
                with self.subTest(name=name), patch("desktop_control.os.name", "nt"), \
                        patch("PIL.ImageGrab.grab", return_value=source):
                    result = capture_desktop_screenshot()
                    data = base64.b64decode(result["image_base64"], validate=True)
                    self.assertGreater(len(data), 0)
                    self.assertLessEqual(len(data), 100_000)
                    self.assertEqual(len(data), result["bytes"])
                    self.assertEqual(source.size, (result["original_width"],
                                                   result["original_height"]))
                    with Image.open(BytesIO(data)) as decoded:
                        decoded.load()
                        self.assertEqual("JPEG", decoded.format)
                        self.assertEqual(decoded.size, (result["width"], result["height"]))
            finally:
                source.close()

    def test_one_fixed_encode_without_mutating_source_or_upscaling(self):
        source = Image.new("RGB", (200, 100), "white")
        try:
            with patch.object(Image.Image, "save", autospec=True, side_effect=Image.Image.save) as save:
                result = encode_desktop_screenshot(source)
            save.assert_called_once()
            self.assertEqual(70, save.call_args.kwargs["quality"])
            self.assertFalse(save.call_args.kwargs["optimize"])
            self.assertFalse(save.call_args.kwargs["progressive"])
            self.assertGreater(len(result.data), 0)
            self.assertEqual((200, 100), (result.width, result.height))
            self.assertEqual((255, 255, 255), source.getpixel((0, 0)))
        finally:
            source.close()

    def test_landscape_frame_preserves_720p_detail(self):
        with Image.new("RGB", (3840, 2160), "white") as source:
            result = encode_desktop_screenshot(source)
            self.assertEqual((1280, 720), (result.width, result.height))

    def test_fast_stream_reduces_synthetic_surface_preserving_input_coordinates(self):
        for size in ((1920, 1080), (3840, 2160), (1080, 1920)):
            with self.subTest(size=size), patch("desktop_control.os.name", "nt"), \
                    patch("PIL.ImageGrab.grab", return_value=Image.new("RGB", size, "white")) as grab:
                result = capture_desktop_screenshot(
                    {"left": -100, "top": 20, "width": size[0], "height": size[1]}, fast_stream=True
                )
                grab.assert_called_once_with(bbox=(-100, 20, size[0] - 100, size[1] + 20), all_screens=True)
                self.assertEqual(size, (result["original_width"], result["original_height"]))
                with Image.open(BytesIO(base64.b64decode(result["image_base64"]))) as decoded:
                    self.assertEqual("JPEG", decoded.format)
                    self.assertEqual((1280, 720) if size[0] > size[1] else (720, 1280), decoded.size)
                self.assertLessEqual(result["bytes"], MAX_SCREENSHOT_BYTES)

    def test_fast_stream_dense_frame_has_one_bounded_fallback(self):
        with Image.frombytes("RGB", (960, 540), Random(0).randbytes(960 * 540 * 3)) as source, \
                patch.object(Image.Image, "save", autospec=True, side_effect=Image.Image.save) as save:
            result = encode_desktop_screenshot(source, fast_stream=True)
            self.assertEqual(2, save.call_count)
            self.assertEqual((640, 360), (result.width, result.height))
            self.assertLessEqual(len(result.data), MAX_SCREENSHOT_BYTES)
            self.assertEqual((960, 540), source.size)

    def test_portrait_frame_keeps_aspect_ratio(self):
        with Image.new("RGB", (1080, 1920), "white") as source:
            result = encode_desktop_screenshot(source)
            self.assertEqual((720, 1280), (result.width, result.height))

    def test_permanently_oversized_frame_stops_after_bounded_retries(self):
        def oversized_save(image, output, **options):
            output.write(b"x" * 100_001)

        with Image.new("RGB", (1280, 720), "white") as source, \
                patch("desktop_control.os.name", "nt"), \
                patch("PIL.ImageGrab.grab", return_value=source), \
                patch.object(Image.Image, "save", autospec=True, side_effect=oversized_save) as save:
            with self.assertRaises(DesktopControlError) as raised:
                capture_desktop_screenshot()
            self.assertEqual("screenshot_too_large", raised.exception.code)
            self.assertEqual(4, save.call_count)

    def test_high_entropy_frame_also_respects_budget(self):
        with Image.frombytes("L", (1280, 720), Random(0).randbytes(1280 * 720)) as source, \
                patch.object(Image.Image, "save", autospec=True, side_effect=Image.Image.save) as save:
            result = encode_desktop_screenshot(source)
            self.assertLessEqual(len(result.data), MAX_SCREENSHOT_BYTES)
            self.assertIn(save.call_count, range(2, 5))

    def test_dense_4k_text_falls_back_without_recapturing_or_losing_coordinates(self):
        with Image.new("RGB", (3840, 2160), "white") as source:
            draw = ImageDraw.Draw(source)
            for y in range(0, source.height, 24):
                draw.text((20, y), "Remote display text and controls 0123456789 " * 15,
                          fill="black")
            with patch("desktop_control.os.name", "nt"), \
                    patch("PIL.ImageGrab.grab", return_value=source) as grab, \
                    patch.object(Image.Image, "save", autospec=True, side_effect=Image.Image.save) as save:
                result = capture_desktop_screenshot()
                grab.assert_called_once()
                self.assertIn(save.call_count, range(2, 5))
                self.assertEqual((3840, 2160), (result["original_width"], result["original_height"]))
                data = base64.b64decode(result["image_base64"], validate=True)
                self.assertLessEqual(len(data), MAX_SCREENSHOT_BYTES)
                with Image.open(BytesIO(data)) as frame:
                    frame.load()
                    self.assertEqual((result["width"], result["height"]), frame.size)


if __name__ == "__main__":
    unittest.main()
