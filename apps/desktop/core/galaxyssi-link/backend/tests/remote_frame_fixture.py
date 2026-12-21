"""Generate test-only Desktop receipts for the Android verifier, without screen access."""

import base64
import io
import json
import random

from PIL import Image

from desktop_screenshot_encoding import encode_desktop_screenshot
from link_protocol import make_envelope
from test_desktop_control import DesktopControlTests


def main():
    case = DesktopControlTests()
    case.setUp()
    try:
        auth = case.authorize()
        for fps in (30, 3, 0):
            with Image.frombytes("L", (3840, 2160), random.Random(42).randbytes(3840 * 2160)) as source:
                jpeg = encode_desktop_screenshot(source, fast_stream=fps > 3)
            with Image.open(io.BytesIO(jpeg.data)) as decoded:
                decoded.load()
                case.assertEqual((jpeg.width, jpeg.height), decoded.size)
            frame = {
                "image_mime": jpeg.mime_type, "image_base64": base64.b64encode(jpeg.data).decode("ascii"),
                "width": jpeg.width, "height": jpeg.height, "bytes": len(jpeg.data),
                "original_width": 3840, "original_height": 2160, "captured_at": int(case.clock() * 1000),
            }
            case.manager._screenshot_provider = lambda: frame
            request = case.request(auth, input_value={"stream_frame": True, "stream_fps": fps} if fps else {})
            if fps:
                request["task_id"] = "desktop-stream-" + request["action_id"]
                request["expires_at"] = request["sent_at"] + 20_000
            receipt = case.manager.execute_request(request, case.client)
            receipt["desktop_id"] = case.identity.signer_id
            reply = make_envelope(receipt, source_id=case.identity.signer_id, target_id=case.client["signal_name"])
            print(json.dumps({"request": request, "reply": reply}))
    finally:
        case.tearDown()


if __name__ == "__main__":
    main()
