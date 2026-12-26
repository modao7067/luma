#!/usr/bin/env python3
import argparse

import numpy as np

from luma_dotplay import add_dot_arguments, add_hdr_argument
from lumadots import Movie, run

WAVE_HZ = 60
IDLE_SECONDS = 2.5


def colors(width, height, t):
    ys, xs = np.mgrid[0:height, 0:width].astype(np.float32)
    phase = (
        np.sin(xs / 31 + t * 0.35)
        + np.sin(ys / 23 - t * 0.28)
        + np.sin((xs + ys) / 41 + t * 0.2)
    )[..., None]
    shift = np.array([0.0, 1.9, 4.1], dtype=np.float32)
    tiles = 1 + 0.7 * ((xs % 16 < 1) | (ys % 16 < 1))[..., None]
    return (62 + 52 * np.cos(phase * 0.9 + shift)) * tiles


def sample(image, xs, ys):
    height, width = image.shape[:2]
    xs = np.clip(xs, 0, width - 1.001)
    ys = np.clip(ys, 0, height - 1.001)
    x0, y0 = xs.astype(np.intp), ys.astype(np.intp)
    fx, fy = (xs - x0)[..., None], (ys - y0)[..., None]
    top = image[y0, x0] * (1 - fx) + image[y0, x0 + 1] * fx
    bottom = image[y0 + 1, x0] * (1 - fx) + image[y0 + 1, x0 + 1] * fx
    return top * (1 - fy) + bottom * fy


class Ripple:
    def __init__(self, movie=None, seed=None):
        self.movie = movie
        self.random = np.random.default_rng(seed)
        self.touched = 0.0
        self.owed = 0.0

    def resize(self, width, height):
        self.level = np.zeros((height, width), dtype=np.float32)
        self.speed = np.zeros_like(self.level)
        self.ys, self.xs = np.mgrid[0:height, 0:width].astype(np.float32)

    def drop(self, x, y, strength, radius):
        distance = (self.xs + 0.5 - x) ** 2 + (self.ys + 0.5 - y) ** 2
        self.level -= strength * np.exp(-distance / (2 * radius * radius))

    def step(self):
        edge = np.pad(self.level, 1, mode="edge")
        pull = (
            edge[:-2, 1:-1] + edge[2:, 1:-1] + edge[1:-1, :-2] + edge[1:-1, 2:]
        ) - 4 * self.level
        self.speed = (self.speed + 0.3 * pull) * 0.99
        self.level += self.speed

    def draw(self, s, t):
        if s.resized:
            self.resize(s.width, s.height)
        for finger in s.fingers:
            self.touched = t
            self.drop(finger.x, finger.y, 9.0 if finger.down else 3.0, 5.0)
        if t - self.touched > IDLE_SECONDS:
            self.touched = t
            self.drop(
                self.random.uniform(0, s.width),
                self.random.uniform(0, s.height),
                4.0,
                4.0,
            )
        self.owed += s.dt * WAVE_HZ
        while self.owed >= 1:
            self.owed -= 1
            self.step()
        slope_y, slope_x = np.gradient(self.level)
        base = (
            self.movie.read(s.width, s.height, t).astype(np.float32)
            if self.movie
            else colors(s.width, s.height, t)
        )
        s.px = sample(base, self.xs + slope_x * 24, self.ys + slope_y * 24)
        shine = np.clip((slope_x + slope_y) * -230, -80, 170)
        s.px += shine[..., None]


def main():
    parser = argparse.ArgumentParser(description='Tap to send ripples through a video, a picture, or a drifting color field.')
    parser.add_argument("media", nargs="?", help="video or picture")
    parser.add_argument("-L", "--landscape", action="store_true")
    add_hdr_argument(parser)
    add_dot_arguments(parser)
    args = parser.parse_args()
    movie = Movie(args.media) if args.media else None
    try:
        run(
            Ripple(movie).draw,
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
