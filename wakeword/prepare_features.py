#!/usr/bin/env python3
"""Augmenta los wav y guarda espectrogramas mmap, como el cuaderno oficial.

El cuaderno usa slide_frames=10 y dos repeticiones en entrenamiento.
Con el tope de disco de esta máquina se usa slide_frames=5 y una
repetición: el desplazamiento sigue simulando la inferencia en streaming,
y el directorio de features cabe junto a los negativos.

La probabilidad de PitchShift sube de 0.1 a 0.5 para que el tono varíe
en una parte grande de los clips. El resto de las probabilidades es el
del cuaderno.
"""

from __future__ import annotations

import os
import shutil
from pathlib import Path

from mmap_ninja.ragged import RaggedMmap
from microwakeword.audio.augmentation import Augmentation
from microwakeword.audio.clips import Clips
from microwakeword.audio.spectrograms import SpectrogramGeneration

DATA = Path(os.environ.get("JARVIS_WAKEWORD_DATA", "/tmp/orca-worker/jarvis-oye"))
WORK = DATA / "work"
SLIDE_FRAMES = 5


def augmenter() -> Augmentation:
    impulses = WORK / "mit_rirs"
    backgrounds = [WORK / "fma_16k"]
    background_paths = [str(path) for path in backgrounds if path.is_dir() and any(path.glob("*.wav"))]
    impulse_paths = [str(impulses)] if impulses.is_dir() and any(impulses.glob("*.wav")) else []
    if not background_paths or not impulse_paths:
        raise SystemExit(
            "Faltan mit_rirs o fma_16k. Corre download_augmentation.py antes."
        )
    return Augmentation(
        augmentation_duration_s=3.2,
        augmentation_probabilities={
            "SevenBandParametricEQ": 0.1,
            "TanhDistortion": 0.1,
            "PitchShift": 0.5,
            "BandStopFilter": 0.1,
            "AddColorNoise": 0.1,
            "AddBackgroundNoise": 0.75,
            "Gain": 1.0,
            "RIR": 0.5,
        },
        impulse_paths=impulse_paths,
        background_paths=background_paths,
        background_min_snr_db=-5,
        background_max_snr_db=10,
        min_jitter_s=0.195,
        max_jitter_s=0.205,
    )


def build_split(input_dir: Path, output_dir: Path, repeat_train: int) -> None:
    if output_dir.exists():
        shutil.rmtree(output_dir)
    output_dir.mkdir(parents=True)
    clips = Clips(
        input_directory=str(input_dir),
        file_pattern="*.wav",
        max_clip_duration_s=None,
        remove_silence=False,
        random_split_seed=10,
        split_count=0.1,
    )
    augment = augmenter()
    for split, split_name, repetition, slide in (
        ("training", "train", repeat_train, SLIDE_FRAMES),
        ("validation", "validation", 1, SLIDE_FRAMES),
        ("testing", "test", 1, 1),
    ):
        split_dir = output_dir / split
        split_dir.mkdir()
        spectrograms = SpectrogramGeneration(
            clips=clips,
            augmenter=augment,
            slide_frames=slide,
            step_ms=10,
        )
        RaggedMmap.from_generator(
            out_dir=str(split_dir / "wakeword_mmap"),
            sample_generator=spectrograms.spectrogram_generator(
                split=split_name, repeat=repetition
            ),
            batch_size=50,
            verbose=True,
        )


def main() -> None:
    build_split(WORK / "generated_samples", WORK / "generated_augmented_features", 1)
    build_split(WORK / "generated_nearmiss", WORK / "generated_nearmiss_features", 1)


if __name__ == "__main__":
    main()
