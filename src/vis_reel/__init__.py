"""Run fframes Python video scripts and read their results.

A video script is a Python file that ends with ``fframes.cli(video)``. Every script
then has the fframes command line: ``timeline``, ``frame``, ``render``, ``inspect`` and
``strip``, each with ``--json``. This module runs those commands with the project's
interpreter and returns typed results. It has no Vis dependency.
"""

from __future__ import annotations

import importlib.util
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from collections.abc import Iterator, Sequence
from dataclasses import dataclass, field
from pathlib import Path
from typing import Annotated, Any

__all__ = [
    "FFramesError",
    "Flicker",
    "FlickerFrame",
    "FrameShot",
    "Gif",
    "Inspection",
    "Rendered",
    "Strip",
    "Timeline",
    "find_python",
    "own_python",
    "has_fframes",
    "flicker",
    "gif",
    "frames",
    "inspect",
    "new",
    "render",
    "run_json",
    "strip",
    "timeline",
]

ANSI = re.compile(r"\x1b\[[0-9;]*m")
STARTER = Path(__file__).with_name("starter.py.in")


class FFramesError(RuntimeError):
    """A video script failed: the fframes error text, or the end of its stderr."""


@dataclass(frozen=True)
class Timeline:
    fps: int
    width: int
    height: int
    duration_frames: int
    duration_seconds: float
    scenes: tuple[dict[str, Any], ...] = ()
    audio: tuple[dict[str, Any], ...] = ()

    def __str__(self) -> str:
        names = ", ".join(str(s.get("name", "?")) for s in self.scenes) or "no scenes"
        return (
            f"{self.width}x{self.height} @ {self.fps} fps, {self.duration_seconds:g} s "
            f"({self.duration_frames} frames); {names}; {len(self.audio)} audio tracks"
        )


@dataclass(frozen=True)
class FrameShot:
    spec: Annotated[str, "The time spec that selected the frame"]
    path: Annotated[str, "The PNG file"]
    frame: int
    seconds: float
    scenes: tuple[str, ...] = ()
    diagnostics: tuple[dict[str, Any], ...] = ()


@dataclass(frozen=True)
class Rendered:
    output: Annotated[str, "The video file"]
    start_frame: int
    end_frame: Annotated[int, "Exclusive"]
    width: int
    height: int
    elapsed_seconds: Annotated[float, "Wall time of the render, encoding included"]
    frames: Annotated[int, "end_frame - start_frame"]
    frames_per_second: Annotated[float, "Rendering speed: frames / elapsed_seconds"]
    size_bytes: Annotated[int, "Size of the video file in bytes"]

    def __str__(self) -> str:
        return (
            f"{self.output}: {self.frames} frames {self.width}x{self.height} in "
            f"{self.elapsed_seconds:.2f} s ({self.frames_per_second:.0f} frames/s), "
            f"{self.size_bytes / 1_000_000:.2f} MB"
        )


@dataclass(frozen=True)
class Gif:
    output: Annotated[str, "The GIF file"]
    frames: int
    fps: int
    width: int
    height: int
    elapsed_seconds: float
    size_bytes: int

    def __str__(self) -> str:
        return (
            f"{self.output}: {self.frames} frames {self.width}x{self.height} at {self.fps} fps, "
            f"{self.size_bytes / 1_000_000:.2f} MB"
        )


@dataclass(frozen=True)
class FlickerFrame:
    frame: Annotated[int, "Zero-based frame index"]
    percent: Annotated[float, "Percentage of analyzed pixels"]


@dataclass(frozen=True)
class Flicker:
    checked_frames: Annotated[int, "Decoded frames; only interior frames have two neighbors"]
    flicker_frames: tuple[FlickerFrame, ...]
    vanished_frames: Annotated[tuple[FlickerFrame, ...], "Possible brief element dropouts"]


@dataclass(frozen=True)
class Inspection:
    checked_frames: int
    findings: tuple[dict[str, Any], ...] = field(default_factory=tuple)

    @property
    def is_clean(self) -> bool:
        return not self.findings


@dataclass(frozen=True)
class Strip:
    output: Annotated[str, "The contact sheet PNG"]
    frames: tuple[int, ...]
    diagnostics: Annotated[tuple[dict[str, Any], ...], "Findings, each with its frame"] = ()


def has_fframes(venv: Path) -> bool:
    """Whether the virtual environment ``venv`` has the fframes package installed."""
    sites = (*venv.glob("lib/python3*/site-packages"), venv / "Lib" / "site-packages")
    return any(any(site.glob("fframes-*.dist-info")) for site in sites)


def own_python() -> str:
    """The interpreter of the environment that holds the fframes this module imports.

    Vis runs extensions with its shared interpreter and puts the packages of the extension
    environment on ``sys.path``, so ``sys.executable`` alone cannot import fframes.
    """
    spec = importlib.util.find_spec("fframes")
    if spec and spec.origin:
        for parent in Path(spec.origin).resolve().parents:
            if (parent / "pyvenv.cfg").is_file():
                for candidate in (parent / "bin" / "python", parent / "Scripts" / "python.exe"):
                    if candidate.exists():
                        return str(candidate)
                break
    return sys.executable


def find_python(script: Path, python: str | None = None) -> str:
    """The interpreter for ``script``: ``python``, ``$FFRAMES_PYTHON``, the nearest ``.venv``
    above the script that has fframes, then the environment of this extension's fframes."""
    if python:
        return python
    if env := os.environ.get("FFRAMES_PYTHON"):
        return env
    for parent in script.resolve().parents:
        venv = parent / ".venv"
        for candidate in (venv / "bin" / "python", venv / "Scripts" / "python.exe"):
            if candidate.exists() and has_fframes(venv):
                return str(candidate)
    return own_python()


def run_json(
    script: str | os.PathLike[str],
    command: list[str],
    *,
    script_args: list[str] | tuple[str, ...] = (),
    renderer: str | None = None,
    scale: float | None = None,
    python: str | None = None,
    cwd: str | os.PathLike[str] | None = None,
    timeout_s: float = 3600,
    exit_codes: tuple[int, ...] = (0,),
) -> Any:
    """Run ``python script [script_args] --json [options] command`` and parse its JSON.

    ``exit_codes``: the exit codes that still give a result (``inspect`` exits 1 on errors).
    """
    path = Path(script)
    if cwd is not None and not path.is_absolute():
        path = Path(cwd) / path
    if not path.is_file():
        raise FileNotFoundError(f"no video script at {path}")
    if scale is not None and scale <= 0:
        raise ValueError(f"scale must be positive, not {scale}")
    argv = [find_python(path, python), str(path), *script_args, "--json"]
    if renderer:
        argv += ["--renderer", renderer]
    if scale is not None:
        argv += [f"--scale={scale}"]
    argv += command
    try:
        done = subprocess.run(
            argv,
            check=False,
            cwd=cwd or path.parent,
            capture_output=True,
            text=True,
            timeout=timeout_s,
            stdin=subprocess.DEVNULL,
        )
    except subprocess.TimeoutExpired as e:
        raise FFramesError(f"{path.name} did not finish in {timeout_s:g} s") from e
    data = _parse(done.stdout)
    cause = _python_traceback(done.stderr)
    if isinstance(data, dict) and "error" in data and len(data) == 1:
        error = ANSI.sub("", str(data["error"])).strip()
        # A Python exception is the cause; the fframes error that follows it is a result.
        raise FFramesError(cause or error)
    if done.returncode not in exit_codes or data is None:
        tail = cause or "\n".join(done.stderr.strip().splitlines()[-15:])
        if "No module named 'fframes'" in done.stderr:
            tail += (
                f"\nfframes is not installed for {argv[0]}. Pass python=... or set "
                "FFRAMES_PYTHON to an interpreter that has it, or install a wheel from "
                "https://github.com/Blockether/fframes-python/releases"
            )
        raise FFramesError(tail or f"{path.name} exited with {done.returncode}")
    return data


def _parse(stdout: str) -> Any:
    """The JSON document of ``stdout``; with progress events before it, its last line."""
    if not stdout.strip():
        return None
    try:
        return json.loads(stdout)
    except json.JSONDecodeError:
        pass
    for line in reversed(stdout.strip().splitlines()):
        try:
            return json.loads(line)
        except json.JSONDecodeError:
            continue
    return None


def _python_traceback(stderr: str) -> str:
    """The last Python traceback in ``stderr``, at most 15 lines from its end."""
    start = stderr.rfind("Traceback (most recent call last)")
    if start < 0:
        return ""
    return "\n".join(stderr[start:].strip().splitlines()[-15:])


def _tuple(value: Any) -> tuple[Any, ...]:
    return tuple(value or ())


def timeline(script: str | os.PathLike[str], **kw: Any) -> Timeline:
    """Scenes, duration and audio tracks of a video script, without rendering."""
    d = run_json(script, ["timeline"], **kw)
    return Timeline(
        fps=d["fps"],
        width=d["width"],
        height=d["height"],
        duration_frames=d["duration_frames"],
        duration_seconds=d["duration_seconds"],
        scenes=_tuple(d.get("scenes")),
        audio=_tuple(d.get("audio")),
    )


def frames(
    script: str | os.PathLike[str],
    at: str,
    output_dir: str | os.PathLike[str],
    *,
    renderer: str | None = None,
    **kw: Any,
) -> tuple[FrameShot, ...]:
    """Render comma-separated time specs to PNG. Skia avoids dropped static groups."""
    d = run_json(
        script, ["frame", at, "-o", str(output_dir)], renderer=renderer or "skia-cpu", **kw
    )
    return tuple(
        FrameShot(
            spec=f["spec"],
            path=f["path"],
            frame=f["frame"],
            seconds=f["seconds"],
            scenes=tuple(str(s) for s in f.get("scenes") or ()),
            diagnostics=_tuple(f.get("diagnostics")),
        )
        for f in d
    )


def render(
    script: str | os.PathLike[str],
    output: str | os.PathLike[str],
    *,
    range: str | None = None,
    draft: bool = False,
    **kw: Any,
) -> Rendered:
    """Render the video, or ``range`` of it (``10s..20s``, a scene name), to ``output``."""
    command = ["render", "-o", str(output)]
    if draft:
        command.append("--draft")
    if range:
        command.append(range)
    d = run_json(script, command, **kw)
    count = d["frames"]["end"] - d["frames"]["start"]
    elapsed = float(d["elapsed_seconds"])
    return Rendered(
        output=d["output"],
        start_frame=d["frames"]["start"],
        end_frame=d["frames"]["end"],
        width=d["width"],
        height=d["height"],
        elapsed_seconds=elapsed,
        frames=count,
        frames_per_second=count / elapsed if elapsed > 0 else 0.0,
        size_bytes=Path(d["output"]).stat().st_size,
    )


def _ffmpeg() -> str:
    binary = shutil.which("ffmpeg")
    if binary is None:
        raise FFramesError("GIF export and flicker checks need ffmpeg on PATH")
    return binary


def _encode(binary: str, args: list[str], timeout_s: float) -> None:
    try:
        done = subprocess.run(
            [binary, "-v", "error", "-nostdin", "-y", *args],
            capture_output=True,
            text=True,
            timeout=timeout_s,
        )
    except subprocess.TimeoutExpired as e:
        raise FFramesError(f"ffmpeg did not finish in {timeout_s:g} s") from e
    if done.returncode:
        raise FFramesError(done.stderr.strip() or f"ffmpeg exited with {done.returncode}")


def _dump_frames(
    script: str | os.PathLike[str], output_dir: Path, indices: Sequence[int], **kw: Any
) -> None:
    """Write a numbered sequence; keep each CLI argument below Windows' command limit."""
    previous: int | None = None
    for start in range(0, len(indices), 512):
        batch = indices[start : start + 512]
        distinct = list(dict.fromkeys(batch))
        at = ",".join(f"{i}f" for i in distinct)
        shots = {shot.frame: shot for shot in frames(script, at, output_dir, **kw)}
        for n, index in enumerate(batch, start):
            target = output_dir / f"frame_{n:08d}.png"
            if index == previous:
                shutil.copyfile(output_dir / f"frame_{n - 1:08d}.png", target)
            else:
                Path(shots[index].path).replace(target)
            previous = index
        # When a repeated source frame straddles two batches, its newly rendered file is unused.
        for shot in shots.values():
            Path(shot.path).unlink(missing_ok=True)


def gif(
    script: str | os.PathLike[str],
    output: str | os.PathLike[str],
    *,
    fps: int = 15,
    width: int | None = None,
    renderer: str | None = None,
    timeout_s: float = 3600,
    **kw: Any,
) -> Gif:
    """Render a silent looping GIF; use Skia to avoid the CPU renderer dropping static groups.

    One palette, no dithering, and full opaque frames avoid palette changes and patch
    compositing in the viewer. Width defaults to the script's width. Requires ffmpeg.
    """
    target = Path(output).expanduser().resolve()
    if target.suffix.lower() != ".gif":
        raise ValueError("GIF output must end in .gif")
    if not 1 <= fps <= 50:
        raise ValueError("GIF fps must be between 1 and 50 (GIF delays are in centiseconds)")
    if width is not None and not 1 <= width <= 65535:
        raise ValueError("GIF width must be between 1 and 65535")
    binary = _ffmpeg()
    started = time.monotonic()
    t = timeline(script, timeout_s=timeout_s, **kw)
    width = t.width if width is None else width
    height = max(1, round(t.height * width / t.width))
    if max(width, height) > 65535:
        raise ValueError("GIF dimensions must be at most 65535 pixels")
    count = (t.duration_frames * fps + t.fps - 1) // t.fps
    indices = [i * t.fps // fps for i in range(count)]
    target.parent.mkdir(parents=True, exist_ok=True)
    with (
        tempfile.TemporaryDirectory(prefix="vis-reel-frames-") as scratch,
        tempfile.TemporaryDirectory(prefix=".vis-reel-gif-", dir=target.parent) as staging,
    ):
        folder = Path(scratch)
        _dump_frames(
            script,
            folder,
            indices,
            renderer=renderer,
            scale=width / t.width,
            timeout_s=timeout_s,
            **kw,
        )
        # fframes rounds rendered dimensions to even values; GIF supports odd dimensions.
        rgb = f"scale={width}:{height},format=rgb24"
        source = ["-framerate", str(fps), "-i", str(folder / "frame_%08d.png")]
        palette = str(folder / "palette.png")
        _encode(
            binary,
            [
                *source,
                "-vf",
                f"{rgb},palettegen=max_colors=128:stats_mode=full:reserve_transparent=0",
                "-frames:v",
                "1",
                palette,
            ],
            timeout_s,
        )
        encoded = Path(staging) / "out.gif"
        _encode(
            binary,
            [
                *source,
                "-i",
                palette,
                "-lavfi",
                f"[0:v]{rgb}[opaque];[opaque][1:v]paletteuse=dither=none",
                "-gifflags",
                "-offsetting-transdiff",
                "-loop",
                "0",
                str(encoded),
            ],
            timeout_s,
        )
        encoded.replace(target)
    return Gif(
        str(target),
        count,
        fps,
        width,
        height,
        time.monotonic() - started,
        target.stat().st_size,
    )


def _ppm_frames(path: Path) -> Iterator[tuple[int, int, bytes]]:
    """Read FFmpeg's P6 RGB frames without holding the whole clip in memory."""
    with path.open("rb") as stream:
        while magic := stream.readline():
            if magic != b"P6\n":
                raise FFramesError("ffmpeg did not produce RGB frames")
            width, height = (int(n) for n in stream.readline().split())
            if stream.readline() != b"255\n":
                raise FFramesError("ffmpeg did not produce 8-bit RGB frames")
            colors = stream.read(width * height * 3)
            if len(colors) != width * height * 3:
                raise FFramesError("ffmpeg produced an incomplete RGB frame")
            yield width, height, colors


def _flicker_pixels(
    before: bytes, current: bytes, after: bytes, width: int, height: int
) -> tuple[float, float]:
    """Percentage of A–B–A pixels and of pixels in dense, flattened 12x12 tiles."""
    if before == current or current == after:
        return 0.0, 0.0
    tile = 12
    cols, rows = (width + tile - 1) // tile, (height + tile - 1) // tile
    counts = [0] * (cols * rows)
    # A missing group often leaves a flat background in its place. Keep channel bounds
    # of the changed pixels per tile, so moving textured regions are less likely to match.
    lows = [[255, 255, 255] for _ in counts]
    highs = [[0, 0, 0] for _ in counts]
    stride = width * 3
    for y in range(height):
        start = y * stride
        end = start + stride
        a, b, c = before[start:end], current[start:end], after[start:end]
        if a == b or b == c:
            continue
        row = y // tile * cols
        for i in range(0, stride, 3):
            if b[i : i + 3] == c[i : i + 3]:
                continue
            if (
                abs(a[i] - b[i]) + abs(a[i + 1] - b[i + 1]) + abs(a[i + 2] - b[i + 2]) > 24
                and abs(a[i] - c[i]) + abs(a[i + 1] - c[i + 1]) + abs(a[i + 2] - c[i + 2]) <= 12
            ):
                k = row + i // (3 * tile)
                counts[k] += 1
                for channel in range(3):
                    value = b[i + channel]
                    lows[k][channel] = min(lows[k][channel], value)
                    highs[k][channel] = max(highs[k][channel], value)
    dense = 0
    for k, count in enumerate(counts):
        area = min(tile, width - k % cols * tile) * min(tile, height - k // cols * tile)
        if count >= area * 0.75 and sum(hi - lo for lo, hi in zip(lows[k], highs[k])) <= 24:
            dense += count
    size = width * height
    return 100 * sum(counts) / size, 100 * dense / size


def flicker(
    path: str | os.PathLike[str],
    *,
    renderer: str | None = None,
    timeout_s: float = 3600,
    threshold_pct: float = 0.25,
    vanished_pct: float = 5.0,
    **kw: Any,
) -> Flicker:
    """Check every frame of a GIF, MP4, or script, downsampled to at most 320 pixels per side.

    A–B–A counts pixels that change and return on the next frame. A possible vanished
    region is a large share of such pixels replaced by nearly flat color. Intentional
    flashes can also trigger it; persistent changes and loop seams are not checked.
    """
    if not 0 < threshold_pct <= 100 or not 0 < vanished_pct <= 100:
        raise ValueError("flicker thresholds must be between 0 (exclusive) and 100")
    path = Path(path).expanduser()
    cwd = kw.get("cwd")
    if cwd is not None and not path.is_absolute():
        path = Path(cwd) / path
    path = path.resolve()
    if not path.is_file():
        raise FileNotFoundError(f"no video or script at {path}")
    binary = _ffmpeg()
    with tempfile.TemporaryDirectory(prefix="vis-reel-flicker-") as scratch:
        folder = Path(scratch)
        if path.suffix.lower() == ".py":
            t = timeline(path, timeout_s=timeout_s, **kw)
            _dump_frames(
                path,
                folder,
                range(t.duration_frames),
                renderer=renderer,
                scale=min(1.0, 320 / max(t.width, t.height)),
                timeout_s=timeout_s,
                **kw,
            )
            source = ["-i", str(folder / "frame_%08d.png")]
        elif path.suffix.lower() in {".gif", ".mp4"}:
            source = ["-i", str(path)]
        else:
            raise ValueError("flicker checks support .gif, .mp4 and .py files")
        rgb = folder / "frames.ppm"
        _encode(
            binary,
            [
                *source,
                "-map",
                "0:v:0",
                "-vf",
                "scale=min(iw\\,320):min(ih\\,320):force_original_aspect_ratio=decrease",
                "-fps_mode",
                "passthrough",
                "-c:v",
                "ppm",
                "-f",
                "image2pipe",
                str(rgb),
            ],
            timeout_s,
        )
        flashes = []
        vanished = []
        before = current = b""
        checked = 0
        for width, height, after in _ppm_frames(rgb):
            if checked >= 2:
                if len(before) != len(after) or len(current) != len(after):
                    raise FFramesError("frame size changed during the flicker check")
                flash, flat = _flicker_pixels(before, current, after, width, height)
                if flash >= threshold_pct:
                    flashes.append(FlickerFrame(checked - 1, flash))
                if flat >= vanished_pct:
                    vanished.append(FlickerFrame(checked - 1, flat))
            before, current = current, after
            checked += 1
    return Flicker(checked, tuple(flashes), tuple(vanished))


def inspect(script: str | os.PathLike[str], **kw: Any) -> Inspection:
    """Check frames for missing media and fonts, clipped text and errors, without encoding."""
    d = run_json(script, ["inspect"], exit_codes=(0, 1), **kw)
    return Inspection(checked_frames=d["checked_frames"], findings=_tuple(d.get("findings")))


def strip(script: str | os.PathLike[str], output: str | os.PathLike[str], **kw: Any) -> Strip:
    """A labelled contact sheet of evenly spaced frames in one PNG."""
    d = run_json(script, ["strip", "-o", str(output)], **kw)
    found = tuple(
        {"frame": shot["frame"], **item}
        for shot in d.get("diagnostics") or ()
        for item in shot.get("diagnostics") or ()
    )
    return Strip(output=d["output"], frames=_tuple(d.get("frames")), diagnostics=found)


def new(
    path: str | os.PathLike[str],
    *,
    title: str = "Hello fframes",
    width: int = 1920,
    height: int = 1080,
    fps: int = 30,
    duration: float = 5.0,
) -> Path:
    """Write a starter video script to ``path``; refuses to overwrite a file."""
    target = Path(path)
    if target.exists():
        raise FileExistsError(f"{target} exists")
    if width <= 0 or height <= 0 or fps <= 0 or duration <= 0:
        raise ValueError("width, height, fps and duration must be positive")
    text = (
        STARTER.read_text()
        .replace("__TITLE__", json.dumps(title))
        .replace("__WIDTH__", str(width))
        .replace("__HEIGHT__", str(height))
        .replace("__FPS__", str(fps))
        .replace("__DURATION__", repr(float(duration)))
        .replace("__CX__", str(width // 2))
        .replace("__CY__", str(height // 2 - 60))
        .replace("__TY__", str(height // 2 + 140))
    )
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(text)
    return target
