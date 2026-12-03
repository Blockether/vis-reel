# Releasing vis-reel

1. If updating the engine, follow [fframes-python's release guide](https://github.com/Blockether/fframes-python/blob/main/RELEASING.md). Wait for the release to have wheels for macOS arm64, Linux x86_64 and aarch64, and Windows x64. Copy all four wheel URLs into `pyproject.toml`, keeping their platform markers. Set the same `fframes-version` in `babashka/src/vis_reel/core.clj`.
2. Set the same version in `pyproject.toml`, `extension.py`, and `vis-extension.json`. Update the lockfile and run the CI checks. Install FFmpeg 5.1 or later on `PATH` so the GIF tests run rather than skip.

   ```bash
   uv lock
   uv sync --locked
   uv run --with ruff ruff format --check .
   uv run --with ruff ruff check .
   uv run --with pytest --with jsonschema pytest tests -q
   (cd babashka && bb test)
   git diff --check
   ```

3. Commit the changes and push `main`. Tag the tested commit `v<version>` and push the tag. The [Release workflow](https://github.com/Blockether/vis-reel/actions/workflows/release.yml) runs platform CI, creates the GitHub release and dispatches publication to the Vis Extension Center. Watch it with `gh run watch <run-id> --exit-status`. Confirm the tag is approved in the [Extension Center publish workflow](https://github.com/Blockether/vis/actions/workflows/extension-publish.yml); if the dispatch token is unset, wait for the scheduled publish.
4. Install or update to the approved version, then confirm `~/.vis/extensions/vis-reel/current` resolves to that version and reload Vis before using the new tools.

   ```bash
   vis-agent extension install blockether/vis-reel --global --version <version> --trust
   # Or, for an existing installation:
   vis-agent extension update blockether/vis-reel --version <version> --trust
   ```

## Before posting a GIF

```python
await reel.gif("videos/intro.py", "out/intro.gif", width=1280)
await reel.flicker("out/intro.gif")
```

Post only after the check reports **0 flicker frames and 0 possible vanished frames**.
Use `reel.gif` rather than converting an MP4: it renders lossless PNGs with Skia by default
and encodes full opaque frames using one palette and no dithering. If the check flags a frame,
compare it with the source frames to tell a render dropout from intentional animation. Fix the
source or export and rerun the check. Play the final GIF in the intended viewer too: the detector
checks decoded frames, not viewer playback.
