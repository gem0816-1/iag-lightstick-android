"""Accept the web editor's v1 cue format within the Android import limits."""

import json
import re

PROJECT_BYTES = 4 * 1024 * 1024
CLOUD_POST_BYTES = PROJECT_BYTES + 8 * 1024
MAX_PROJECTS_PER_ACCOUNT = 200
MAX_BYTES_PER_ACCOUNT = 128 * 1024 * 1024
PROJECT_ID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
RGB = re.compile(r"#[0-9a-fA-F]{6}")
SPEED_MODES = {"breathing", "flash", "fast_flash", "slow_flash"}
MODES = SPEED_MODES | {"solid", "off", "gradient"}
PROJECT_KEYS = {"version", "fps", "start_frame", "timecode_start", "timeline_name", "duration_frames", "cues"}
CUE_KEYS = {"start_frame", "end_frame", "mode", "color", "end_color", "speed", "brightness"}


def record(value, keys):
    if not isinstance(value, dict) or value.keys() - keys:
        raise ValueError("Invalid cue object")
    return value


def number(value, minimum, maximum):
    if type(value) is not int or not minimum <= value <= maximum:
        raise ValueError("Invalid cue integer")
    return value


def short_text(value):
    if not isinstance(value, str) or len(value.encode("utf-16-le")) > 2048:
        raise ValueError("Invalid cue text")
    return value


def color(value):
    if not isinstance(value, str) or not RGB.fullmatch(value):
        raise ValueError("Invalid cue color")


def encode_project(value):
    project = record(value, PROJECT_KEYS)
    number(project.get("version", 1), 1, 1)
    fps = record(project.get("fps"), {"numerator", "denominator"})
    numerator = number(fps.get("numerator"), 1, 1_000_000)
    denominator = number(fps.get("denominator"), 1, 1_000_000)
    if numerator > denominator * 1000:
        raise ValueError("Invalid frame rate")
    max_frames = 86_400 * numerator // denominator
    number(project.get("start_frame", 0), 0, 2**53 - 1)
    short_text(project.get("timecode_start", "00:00:00:00"))
    name = short_text(project.get("timeline_name", ""))
    cues = project.get("cues")
    if not isinstance(cues, list) or len(cues) > 50_000:
        raise ValueError("Invalid cue list")
    ranges = []
    for value in cues:
        cue = record(value, CUE_KEYS)
        start = number(cue.get("start_frame"), 0, max_frames - 1)
        end = number(cue.get("end_frame"), start + 1, max_frames)
        mode = cue.get("mode")
        if not isinstance(mode, str) or mode not in MODES:
            raise ValueError("Invalid cue mode")
        color(cue.get("color", "#000000"))
        end_color = cue.get("end_color")
        if (mode == "gradient") != (end_color is not None):
            raise ValueError("Invalid gradient")
        if end_color is not None:
            color(end_color)
        speed = cue.get("speed")
        if speed is not None:
            number(speed, 1, 255)
            if mode not in SPEED_MODES:
                raise ValueError("Invalid speed mode")
        number(cue.get("brightness", 100), 0, 100)
        ranges.append((start, end))
    last_end = 0
    for start, end in sorted(ranges):
        if start < last_end:
            raise ValueError("Overlapping cues")
        last_end = end
    duration = project.get("duration_frames")
    number(last_end if duration is None else duration, max(1, last_end), max_frames)
    payload = json.dumps(project, ensure_ascii=False, allow_nan=False, sort_keys=True,
                         separators=(",", ":")).encode("utf-8")
    display_name = "".join(c if c.isprintable() else " " for c in name).strip()[:160]
    return display_name or "未命名编排", payload
