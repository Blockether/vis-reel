"""Video with a one-frame dropout for both tool implementations."""

import sys

import fframes as ff

TEMPLATE = ff.template("""<svg xmlns="http://www.w3.org/2000/svg" width="96" height="72">
<rect width="96" height="72" fill="white"/>
<rect x="12" y="12" width="72" height="48" fill="navy" opacity="{opacity}"/>
</svg>""")


class Video:
    width, height, fps, duration = 96, 72, 10, 0.6

    def render_frame(self, frame, ctx):
        return TEMPLATE(opacity=0 if frame.index == 2 else 1)


if __name__ == "__main__":
    sys.exit(ff.cli(Video()))
