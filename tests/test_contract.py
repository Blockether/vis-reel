"""Check the reel contract and compare both tool implementations."""

import dataclasses
import importlib.util
import inspect
import json
import os
import shutil
import subprocess
import sys
import tomllib
from pathlib import Path
from types import SimpleNamespace

import pytest

ROOT = Path(__file__).resolve().parents[1]
CONTRACT = json.loads((ROOT / "vis-extension.json").read_text())


def package_result(result):
    """Give the result validator the package definitions."""
    return {**result, "$defs": CONTRACT["$defs"]}


@pytest.fixture
def reel(monkeypatch):
    spec = importlib.util.spec_from_file_location("reel_contract_extension", ROOT / "extension.py")
    module = importlib.util.module_from_spec(spec)
    monkeypatch.setitem(sys.modules, spec.name, module)
    spec.loader.exec_module(module)
    return module


def test_contract_matches_python(reel):
    from blockether.vis._declare import discover

    spec = discover(reel).to_declaration()
    tools = {item["name"] for item in spec["symbols"][0]["methods"]}
    assert tools == {t["id"] for t in CONTRACT["tools"]}
    for tool in CONTRACT["tools"]:
        fn = getattr(reel.Reel(), tool["id"])
        assert tool["doc"] == inspect.getdoc(fn)
        assert [p["name"] for p in tool["parameters"]] == list(inspect.signature(fn).parameters)
        for param in tool["parameters"]:
            python_param = inspect.signature(fn).parameters[param["name"]]
            assert param["required"] == (python_param.default is inspect.Parameter.empty)
            if not param["required"]:
                assert param["default"] == python_param.default
    assert CONTRACT["prompts"]["python"] == reel.PROMPT
    project = tomllib.loads((ROOT / "pyproject.toml").read_text())["project"]
    assert CONTRACT["version"] == project["version"]
    assert (ROOT / "src/vis_reel/starter.py.in").read_bytes() == (
        ROOT / "babashka/resources/vis_reel/starter.py.in"
    ).read_bytes()


def test_contract_schema():
    if not (schema_dir := os.environ.get("VIS_CONTRACT_SCHEMA_DIR")):
        pytest.skip("Set VIS_CONTRACT_SCHEMA_DIR to the Vis schema directory")
    from jsonschema import Draft202012Validator
    from referencing import Registry, Resource

    schemas = (json.loads(p.read_bytes()) for p in Path(schema_dir).glob("*.json"))
    registry = Registry().with_resources((s["$id"], Resource.from_contents(s)) for s in schemas)
    schema = registry.contents("https://vis.blockether.com/schema/extension.json")
    Draft202012Validator(schema, registry=registry).validate(CONTRACT)


def test_babashka_parity(reel, tmp_path, monkeypatch):
    if not (bb := shutil.which("bb")) or not shutil.which("ffmpeg"):
        pytest.skip("Babashka and FFmpeg are required for parity")
    from jsonschema import Draft202012Validator

    workspace = tmp_path.resolve()
    scratch = workspace / "scratch"
    scratch.mkdir()
    shutil.copyfile(ROOT / "tests/fixtures/reel_parity.py", workspace / "fixture.py")
    result = subprocess.run(
        [
            bb,
            "--classpath",
            os.pathsep.join(["src", "resources", "test"]),
            "-m",
            "vis-reel.core-test",
            str(workspace),
            str(scratch),
            sys.executable,
        ],
        cwd=ROOT / "babashka",
        check=True,
        capture_output=True,
        text=True,
        timeout=60,
    )
    actual = json.loads(result.stdout)
    (workspace / "copy.py").unlink()
    monkeypatch.setenv("FFRAMES_PYTHON", sys.executable)
    monkeypatch.setattr(reel, "_root", lambda: workspace)
    attachments = []

    def publish(path, *, label, audience=None):
        attachments.append(
            {
                "path": str(Path(path)),
                "label": label,
                **({"audience": audience} if audience else {}),
            }
        )
        return SimpleNamespace(id=label)

    monkeypatch.setattr(reel.vis.Attachment, "publish", publish)
    r = reel.Reel()
    new = r.new("copy.py", title="Hello é😀", width=96, height=72, fps=10, duration=0.6)
    expected = {
        "new": new,
        "starter": Path(new).read_text(),
        "timeline": dataclasses.asdict(r.timeline("fixture.py")),
        "frames": dataclasses.asdict(r.frames("fixture.py", "0s,20%,end", "frames")),
        "strip": dataclasses.asdict(r.strip("fixture.py", "contact.png")),
        "inspect": dataclasses.asdict(r.inspect("fixture.py")),
        "render": dataclasses.asdict(
            r.render("fixture.py", "fixed.mp4", range="0s..end", draft=True)
        ),
        "gif": dataclasses.asdict(r.gif("fixture.py", "clip.gif", width=65, fps=15)),
        "flicker": dataclasses.asdict(r.flicker("fixture.py")),
        "attachments": attachments,
    }
    assert expected["flicker"]["flicker_frames"][0]["frame"] == 2
    for tool in CONTRACT["tools"]:
        Draft202012Validator(package_result(tool["result"])).validate(actual[tool["id"]])
    assert "(reel/frames" in actual.pop("guide")
    assert "await reel.frames" in r.guide()
    for results in (actual, expected):
        rendered = results["render"]["rendered"]
        elapsed = rendered.pop("elapsed_seconds")
        assert rendered.pop("frames_per_second") == pytest.approx(rendered["frames"] / elapsed)
        # Wall times differ between runs.
        assert results["gif"]["rendered"].pop("elapsed_seconds") > 0
    assert actual == json.loads(json.dumps(expected))
