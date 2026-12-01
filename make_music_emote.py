"""Generate an Emotecraft no-keyframe animation with a same-name Opus track."""
import argparse
import json
from pathlib import Path
import re
import struct
import subprocess
import tempfile
from uuid import uuid5, NAMESPACE_URL

RATE = 48_000
MAX_SECONDS = 600
# Leave headroom below the upstream 1 MiB limit for the emote and packet headers.
MAX_BYTES = 900 * 1024


def opus_samples(data: bytes) -> int:
    """Read the duration of the mono, single-stream Ogg Opus output from FFmpeg."""
    offset = 0
    pre_skip = None
    final = None
    while offset < len(data):
        if offset + 27 > len(data) or data[offset:offset + 5] != b"OggS\0":
            raise ValueError("FFmpeg did not produce a valid Ogg page")
        flags = data[offset + 5]
        segments = data[offset + 26]
        body = offset + 27 + segments
        end = body + sum(data[offset + 27:body])
        if end > len(data) or final is not None:
            raise ValueError("Truncated or chained Ogg stream")
        if offset == 0:
            if not flags & 2 or data[body:body + 10] != b"OpusHead\x01\x01" or end < body + 19:
                raise ValueError("Expected a mono Opus stream")
            pre_skip = struct.unpack_from("<H", data, body + 10)[0]
        if flags & 4:
            final = struct.unpack_from("<Q", data, offset + 6)[0]
        offset = end
    if final is None or pre_skip is None or not 0 < final - pre_skip <= MAX_SECONDS * RATE:
        raise ValueError("Audio must be nonempty and no longer than 10 minutes")
    return final - pre_skip


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("audio", type=Path, help="Local audio file to convert")
    parser.add_argument("--id", required=True, help="Unique lowercase file/animation ID")
    parser.add_argument("--name", help="Display name, defaults to the ID")
    parser.add_argument("--out", type=Path, default=Path("output"))
    parser.add_argument("--ffmpeg", default="ffmpeg", help="Path to FFmpeg with libopus enabled")
    parser.add_argument("--bitrate", type=int, default=48, help="Target bitrate, in kbps (default 48)")
    args = parser.parse_args()
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]{0,63}", args.id):
        parser.error("--id must contain 1–64 lowercase letters, digits, underscores or hyphens")
    if not 12 <= args.bitrate <= 96:
        parser.error("--bitrate must be from 12 through 96 kbps")
    source = args.audio.resolve()
    if not source.is_file():
        parser.error(f"Not a local file: {source}")
    animation = args.out / (args.id + ".json")
    audio = args.out / (args.id + ".opus")
    if animation.exists() or audio.exists():
        parser.error("Output already exists; use another ID or directory")

    try:
        with tempfile.TemporaryDirectory(prefix="emote-opus-") as temp:
            encoded = Path(temp) / "audio.opus"
            subprocess.run([
                args.ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error",
                "-i", str(source), "-map", "0:a:0", "-map_metadata", "-1",
                "-t", str(MAX_SECONDS + 1), "-ac", "1", "-ar", str(RATE),
                "-c:a", "libopus", "-b:a", f"{args.bitrate}k", "-vbr", "constrained",
                "-f", "opus", str(encoded),
            ], check=True)
            if encoded.stat().st_size > MAX_BYTES:
                raise ValueError("Opus exceeds the 900 KiB budget; use a shorter track or lower --bitrate")
            data = encoded.read_bytes()
        samples = opus_samples(data)
        # Round up to a complete tick, plus two ticks before the emote stops the sound.
        ticks = (samples * 20 + RATE - 1) // RATE + 2
        payload = {
            "format_version": "1.8.0",
            "geckolib_format_version": 2,
            "animations": {
                args.id: {
                    "animation_length": ticks / 20,
                    "loop": False,
                    "player_animation_library": {
                        "name": {"text": args.name or args.id},
                        "uuid": str(uuid5(NAMESPACE_URL, "emotecraft-music:" + args.id)),
                    },
                    "bones": {},
                }
            },
        }
        args.out.mkdir(parents=True, exist_ok=True)
        with audio.open("xb") as output:
            output.write(data)
        try:
            with animation.open("x", encoding="utf-8", newline="\n") as output:
                json.dump(payload, output, ensure_ascii=True, indent=2)
                output.write("\n")
        except OSError:
            audio.unlink()
            raise
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"Cannot create emote: {exc}\n")
    print(f"{animation.resolve()}\n{audio.resolve()}\n{samples / RATE:.3f}s, {len(data)} bytes; animation {ticks} ticks")


if __name__ == "__main__":
    main()
