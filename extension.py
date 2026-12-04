"""vis-reel: Vis tools for fframes videos written in Python: scaffold, inspect, render frames and video."""

from __future__ import annotations

import json
import os
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Annotated

from blockether import vis
from blockether.vis import activity

import vis_reel as core
from vis_reel import Flicker, FrameShot, Gif, Inspection, Rendered, Timeline

MAX_ATTACHED_FRAMES = 8
MAX_ATTACHED_VIDEO_BYTES = 64 * 1024 * 1024


@dataclass(frozen=True)
class Frames:
    shots: tuple[FrameShot, ...]
    attachment_ids: Annotated[tuple[str, ...], "Attached PNGs, in shot order"] = ()

    def __str__(self) -> str:
        lines = [f"{s.spec}: frame {s.frame} ({s.seconds:.2f} s) -> {s.path}" for s in self.shots]
        for s in self.shots:
            lines += [f"  {d.get('severity')}: {d.get('message')}" for d in s.diagnostics]
        return "\n".join(lines)


@dataclass(frozen=True)
class Video:
    rendered: Rendered
    attachment_id: Annotated[str | None, "The attached video, when it is small enough"] = None

    def __str__(self) -> str:
        return str(self.rendered)


@dataclass(frozen=True)
class Animation:
    rendered: Gif
    attachment_id: Annotated[str | None, "The attached GIF, when it is small enough"] = None

    def __str__(self) -> str:
        return str(self.rendered)


@dataclass(frozen=True)
class Sheet:
    output: str
    frames: tuple[int, ...]
    attachment_id: str | None = None
    diagnostics: Annotated[tuple[dict, ...], "Findings, each with its frame"] = ()


def _root() -> Path:
    return vis.context.workspace_root()


def _path(path: str | os.PathLike[str]) -> Path:
    p = Path(path).expanduser()
    return p if p.is_absolute() else _root() / p


def _scratch(script: Path, kind: str) -> Path:
    base = Path(os.environ.get("TMPDIR") or tempfile.gettempdir())
    return base / "vis-reel" / script.stem / kind


def _opts(script_args, renderer, scale, python, timeout_s=3600.0) -> dict:
    return {
        "script_args": tuple(script_args or ()),
        "renderer": renderer,
        "scale": scale,
        "python": python,
        "cwd": _root(),
        "timeout_s": timeout_s,
    }


def _findings(items) -> tuple[activity.ActivityBlock, ...]:
    rows = tuple(
        (str(d.get("severity", "")), str(d.get("message", "")))[:2] for d in list(items)[:50]
    )
    return (activity.ActivityTable(("Severity", "Finding"), rows),) if rows else ()


def _timeline_activity(*, phase, result, **_):
    if phase != "success":
        return None
    rows = tuple(
        (
            str(s.get("name", "")),
            str(s.get("start_seconds", s.get("start", ""))),
            str(s.get("duration_seconds", s.get("duration", ""))),
        )
        for s in result.scenes
    )
    content = (activity.ActivityTable(("Scene", "Start", "Duration"), rows),) if rows else ()
    return activity.ActivityPresentation("Read video timeline", str(result), content)


def _frames_activity(*, phase, result, **_):
    if phase != "success":
        return None
    images = tuple(
        activity.ActivityImage(aid, f"{s.spec} (frame {s.frame})")
        for s, aid in zip(result.shots, result.attachment_ids)
    )
    problems = sum(len(s.diagnostics) for s in result.shots)
    summary = f"{len(result.shots)} frames" + (f", {problems} findings" if problems else "")
    found = _findings(d for s in result.shots for d in s.diagnostics)
    return activity.ActivityPresentation("Render video frames", summary, images + found)


def _render_activity(*, phase, result, **_):
    if phase != "success":
        return None
    content = (
        (activity.ActivityVideo(result.attachment_id, Path(result.rendered.output).name),)
        if result.attachment_id
        else ()
    )
    return activity.ActivityPresentation("Render video", str(result.rendered), content)


def _gif_activity(*, phase, result, **_):
    if phase != "success":
        return None
    content = (
        (activity.ActivityImage(result.attachment_id, Path(result.rendered.output).name),)
        if result.attachment_id
        else ()
    )
    return activity.ActivityPresentation("Render GIF", str(result.rendered), content)


def _inspect_activity(*, phase, result, **_):
    if phase != "success":
        return None
    summary = f"{result.checked_frames} frames checked, " + (
        "no findings" if result.is_clean else f"{len(result.findings)} findings"
    )
    return activity.ActivityPresentation("Inspect video", summary, _findings(result.findings))


def _strip_activity(*, phase, result, **_):
    if phase != "success":
        return None
    content = (
        (activity.ActivityImage(result.attachment_id, "Contact sheet"),)
        if result.attachment_id
        else ()
    )
    summary = f"{len(result.frames)} frames" + (
        f", {len(result.diagnostics)} findings" if result.diagnostics else ""
    )
    found = _findings(result.diagnostics)
    return activity.ActivityPresentation("Make contact sheet", summary, content + found)


def _new_activity(*, phase, result, **_):
    if phase != "success":
        return None
    return activity.ActivityPresentation("Create video script", str(result))


PROMPT = """Use `reel` to make a video in one Python file with `fframes`.
Before the first video in this session, read the full guide with `doc("reel.guide")`.
Start with `reel.new`, then write the video. Run `reel.frames` and look at the attached PNGs. Fix the findings. Check the motion with `reel.strip` and run `reel.inspect`. Then run `reel.render`."""

ext = vis.Extension()


@ext.callback("prompt")
def _prompt(_env):
    return PROMPT.strip()


class Reel:
    """fframes videos written in Python: a script that ends with `fframes.cli(video)`.

    `script` paths are relative to the workspace. Each call runs the script in a new
    process with `python`, else `$FFRAMES_PYTHON`, else the nearest `.venv` above the
    script that has fframes, else the interpreter of this extension, which has fframes. `script_args` go to the script's own arguments (for example
    `["--slug", "Ada"]`). `renderer` is "cpu", "skia-cpu" or "gpu". GIF and PNG frame dumps
    default to Skia to avoid dropped static groups; normal renders keep the video's default.
    A failed script raises `FFramesError` with the fframes error or the
    end of the traceback. See `doc("reel.guide")` for the video guide.
    """

    def guide(self) -> str:
        contract = json.loads(Path(__file__).with_name("vis-extension.json").read_text())
        return next(row["doc"] for row in contract["groups"][0]["methods"] if row["id"] == "guide")

    @ext.method(activity=activity.Activity(render=_timeline_activity))
    def timeline(
        self,
        script: str,
        *,
        script_args: list[str] | None = None,
        python: str | None = None,
    ) -> Timeline:
        return core.timeline(_path(script), **_opts(script_args, None, None, python, 300))

    @ext.method(activity=activity.Activity(render=_frames_activity))
    def frames(
        self,
        script: str,
        at: str = "0s,50%,end",
        output_dir: str | None = None,
        *,
        renderer: str | None = None,
        scale: float | None = None,
        script_args: list[str] | None = None,
        python: str | None = None,
        attach: bool = True,
    ) -> Frames:
        path = _path(script)
        out = _path(output_dir) if output_dir else _scratch(path, "frames")
        shots = core.frames(path, at, out, **_opts(script_args, renderer, scale, python))
        ids: list[str] = []
        if attach:
            for s in shots[:MAX_ATTACHED_FRAMES]:
                attachment = vis.Attachment.publish(s.path, label=f"{path.stem} {s.spec}")
                ids.append(attachment.id)
        return Frames(shots, tuple(ids))

    @ext.method(activity=activity.Activity(render=_render_activity))
    def render(
        self,
        script: str,
        output: str | None = None,
        *,
        range: str | None = None,
        draft: bool = False,
        renderer: str | None = None,
        scale: float | None = None,
        script_args: list[str] | None = None,
        python: str | None = None,
        timeout_s: float = 3600.0,
        attach: bool = True,
    ) -> Video:
        path = _path(script)
        out = _path(output) if output else _root() / "out" / f"{path.stem}.mp4"
        out.parent.mkdir(parents=True, exist_ok=True)
        rendered = core.render(
            path,
            out,
            range=range,
            draft=draft,
            **_opts(script_args, renderer, scale, python, timeout_s),
        )
        aid = None
        if attach and Path(rendered.output).stat().st_size <= MAX_ATTACHED_VIDEO_BYTES:
            aid = vis.Attachment.publish(
                rendered.output, label=Path(rendered.output).name, audience="user"
            ).id
        return Video(rendered, aid)

    @ext.method(activity=activity.Activity(render=_gif_activity))
    def gif(
        self,
        script: str,
        output: str,
        *,
        fps: int = 15,
        width: int | None = None,
        renderer: str | None = None,
        script_args: list[str] | None = None,
        python: str | None = None,
        timeout_s: float = 3600.0,
        attach: bool = True,
    ) -> Animation:
        opts = _opts(script_args, renderer, None, python, timeout_s)
        opts.pop("scale")
        rendered = core.gif(_path(script), _path(output), fps=fps, width=width, **opts)
        aid = None
        if attach and rendered.size_bytes <= MAX_ATTACHED_VIDEO_BYTES:
            aid = vis.Attachment.publish(
                rendered.output, label=Path(rendered.output).name, audience="user"
            ).id
        return Animation(rendered, aid)

    def flicker(
        self,
        path: str,
        *,
        threshold_pct: float = 0.25,
        vanished_pct: float = 5.0,
        renderer: str | None = None,
        script_args: list[str] | None = None,
        python: str | None = None,
        timeout_s: float = 3600.0,
    ) -> Flicker:
        opts = _opts(script_args, renderer, None, python, timeout_s)
        opts.pop("scale")
        return core.flicker(
            _path(path), threshold_pct=threshold_pct, vanished_pct=vanished_pct, **opts
        )

    @ext.method(activity=activity.Activity(render=_inspect_activity))
    def inspect(
        self,
        script: str,
        *,
        script_args: list[str] | None = None,
        python: str | None = None,
    ) -> Inspection:
        return core.inspect(_path(script), **_opts(script_args, None, None, python))

    @ext.method(activity=activity.Activity(render=_strip_activity))
    def strip(
        self,
        script: str,
        output: str | None = None,
        *,
        script_args: list[str] | None = None,
        python: str | None = None,
        attach: bool = True,
    ) -> Sheet:
        path = _path(script)
        out = _path(output) if output else _scratch(path, "strip") / f"{path.stem}.png"
        out.parent.mkdir(parents=True, exist_ok=True)
        sheet = core.strip(path, out, **_opts(script_args, None, None, python))
        aid = (
            vis.Attachment.publish(sheet.output, label=f"{path.stem} contact sheet").id
            if attach
            else None
        )
        return Sheet(sheet.output, sheet.frames, aid, sheet.diagnostics)

    @ext.method(activity=activity.Activity(render=_new_activity))
    def new(
        self,
        path: str,
        *,
        title: str = "Hello fframes",
        width: int = 1920,
        height: int = 1080,
        fps: int = 30,
        duration: float = 5.0,
    ) -> str:
        return str(
            core.new(
                _path(path), title=title, width=width, height=height, fps=fps, duration=duration
            )
        )


ext.expose(Reel(), name="reel")
