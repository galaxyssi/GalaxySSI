"""Bounded JPEG encoding for remote display frames."""

from io import BytesIO
from typing import Any

from image_transport import TransportImage


MAX_SCREENSHOT_BYTES = 100_000
SCREENSHOT_MAX_DIMENSION = 1280
SCREENSHOT_JPEG_QUALITY = 70
STREAM_MAX_DIMENSION = 960
STREAM_JPEG_QUALITY = 55


def encode_desktop_screenshot(source: Any, *, fast_stream: bool = False) -> TransportImage | None:
    from PIL import Image

    # Reduce common 1080p/4K RGB grabs directly, without copying the whole desktop.
    limit = STREAM_MAX_DIMENSION if fast_stream else SCREENSHOT_MAX_DIMENSION
    factor = max(source.size) // limit
    if fast_stream and source.mode == "RGB" and factor >= 2:
        image = source.reduce(factor)
    else:
        image = source.convert("RGB")
    try:
        image.thumbnail(
            (limit, limit),
            Image.Resampling.BILINEAR,
            reducing_gap=2.0,
        )
        encoded = _encode_jpeg(image, STREAM_JPEG_QUALITY if fast_stream else SCREENSHOT_JPEG_QUALITY)
        if encoded is not None or not fast_stream:
            return encoded
        # One bounded fallback for dense motion; never retry still/legacy screenshots.
        image.thumbnail((512, 512), Image.Resampling.BILINEAR)
        return _encode_jpeg(image, 40)
    finally:
        image.close()


def _encode_jpeg(image: Any, quality: int) -> TransportImage | None:
    with BytesIO() as output:
        image.save(output, format="JPEG", quality=quality,
                   subsampling=2, optimize=False, progressive=False)
        data = output.getvalue()
    if len(data) > MAX_SCREENSHOT_BYTES:
        return None
    return TransportImage(data, image.width, image.height)
