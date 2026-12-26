#!/usr/bin/env python3
import argparse

import numpy as np

from luma_dotplay import add_dot_arguments, add_hdr_argument
from lumadots import Movie, run

GENERATIONS_PER_SECOND = 14
IDLE_SECONDS = 4.0
TRAIL = 0.93


def around(values):
    rows = values + np.roll(values, 1, 0) + np.roll(values, -1, 0)
    return rows + np.roll(rows, 1, 1) + np.roll(rows, -1, 1) - values


def hue(phase):
    shift = np.array([0.0, 2.1, 4.2], dtype=np.float32)
    return 140 + 115 * np.cos(np.asarray(phase, dtype=np.float32)[..., None] + shift)


class Life:
    def __init__(self, movie=None, seed=None):
        self.movie = movie
        self.random = np.random.default_rng(seed)
        self.watching = movie is not None
        self.owed = 0.0
        self.touched = 0.0

    def soup(self, width, height):
        ys, xs = np.mgrid[0:height, 0:width].astype(np.float32)
        phase = self.random.uniform(0, 6.3)
        self.color = hue(phase + 2 * np.sin(xs / 47) + 2 * np.sin(ys / 37))
        self.alive = self.random.random((height, width)) < 0.28
        self.trail = np.zeros((height, width, 3), dtype=np.float32)

    def awaken(self, image):
        self.color = image.astype(np.float32)
        light = self.color @ np.array([0.299, 0.587, 0.114], dtype=np.float32)
        low, high = np.percentile(light, (5, 95))
        chance = np.clip((light - low) / max(1.0, high - low), 0, 1) * 0.55
        self.alive = self.random.random(light.shape) < chance
        self.trail = self.color.copy()

    def sprinkle(self, x, y, t):
        height, width = self.alive.shape
        ys, xs = np.ogrid[0:height, 0:width]
        near = np.hypot(xs + 0.5 - x, ys + 0.5 - y) < 9
        born = near & (self.random.random(near.shape) < 0.4)
        self.alive |= born
        self.color[born] = hue(t * 0.9)

    def step(self):
        alive = self.alive.astype(np.float32)
        neighbors = around(alive)
        parents = around(self.color * alive[..., None])
        born = ~self.alive & (neighbors == 3)
        self.color[born] = parents[born] / 3
        self.trail = np.where(
            self.alive[..., None], self.color * 0.6, self.trail * TRAIL
        )
        self.alive = born | (self.alive & ((neighbors == 2) | (neighbors == 3)))

    def draw(self, s, t):
        restart = " " in s.keys
        if self.movie is None:
            if s.resized or restart:
                self.soup(s.width, s.height)
        elif self.watching or s.resized or restart:
            image = self.movie.read(s.width, s.height, t)
            s.px[:] = image
            if not self.watching or not (s.taps or restart):
                self.watching = True
                return
            self.watching = False
            self.touched = t
            self.awaken(image)
        for finger in s.fingers:
            self.touched = t
            self.sprinkle(finger.x, finger.y, t)
        if t - self.touched > IDLE_SECONDS:
            self.touched = t
            self.sprinkle(
                self.random.uniform(0, s.width), self.random.uniform(0, s.height), t
            )
        self.owed += s.dt * GENERATIONS_PER_SECOND
        while self.owed >= 1:
            self.owed -= 1
            self.step()
        s.px[:] = np.where(self.alive[..., None], self.color + 25, self.trail)


def main():
    parser = argparse.ArgumentParser(
        description="Conway's Game of Life whose newborn cells inherit their parents' colors.\n\nWith a video or picture, the first tap freezes the frame and brings it to life.\nTaps sprinkle new cells. Space returns to the video, or reseeds without one.", formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("media", nargs="?", help="video or picture")
    parser.add_argument("-L", "--landscape", action="store_true")
    add_hdr_argument(parser)
    add_dot_arguments(parser)
    args = parser.parse_args()
    movie = Movie(args.media) if args.media else None
    try:
        run(
            Life(movie).draw,
            landscape=args.landscape,
            gamma=None if movie else 1.0,
            hdr=args.hdr,
            round_dots=args.round,
            halftone=args.halftone,
        )
    finally:
        if movie:
            movie.close()


if __name__ == "__main__":
    main()
