"""Rebuild the original procedural demo recordings (Python 3 + FFmpeg)."""
from array import array
import json
import math
from pathlib import Path
import subprocess
import sys

OUT = Path(__file__).resolve().parents[1] / "public" / "demo"
ALBUMS = [
    ("First Light", "Daybreak", "Glass Keys", (60, 64, 67, 71), "#cf905c"),
    ("Tide Lines", "Harbour", "Low Water", (57, 60, 64, 67), "#57918c"),
    ("Signal Room", "Shortwave", "North Circuit", (62, 65, 69, 72), "#98648f"),
    ("Evening Walk", "Dusk", "Slow Lantern", (55, 59, 62, 66), "#6d7fa6"),
]
RATE = 24000
DURATION = 12


def record(path, notes, variation):
    beat = 0.375 + variation * 0.025
    pcm = array("h")
    for i in range(RATE * DURATION):
        time = i / RATE
        step = int(time / beat)
        age = time - step * beat
        pitch = notes[(step * (1 + variation % 2) + step // 3 + variation) % len(notes)]
        frequency = 440 * 2 ** ((pitch - 69) / 12)
        phase = 2 * math.pi * frequency * age
        envelope = min(1, age * 65) * math.exp(-age * 8)
        melody = (math.sin(phase) + 0.19 * math.sin(2 * phase)) * envelope
        bass = math.sin(2 * math.pi * frequency / 2 * age) * envelope
        fade = min(1, (DURATION - time) * 2)
        for pan in (0.86, 1):
            pcm.append(round((pan * melody + 0.31 * bass) * fade * 13000))
    if sys.byteorder != "little":
        pcm.byteswap()
    subprocess.run(
        ["ffmpeg", "-v", "error", "-y", "-f", "s16le", "-ar", str(RATE),
         "-ac", "2", "-i", "pipe:0", "-map_metadata", "-1", "-c:a", "aac",
         "-b:a", "96k", "-movflags", "+faststart", str(path)],
        input=pcm.tobytes(), check=True,
    )


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    songs = []
    for number, (album, theme, artist, notes, color) in enumerate(ALBUMS, 1):
        sleeve = f"cover-{number}.png"
        # Generate a simple two-tone sleeve without external fonts or images.
        subprocess.run(["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
                        f"color=c=0x{color[1:]}:s=384x384",
                        "-vf", f"drawgrid=w={32 + number * 9}:h={40 + number * 7}:t=3:c=white@0.6",
                        "-frames:v", "1", str(OUT / sleeve)], check=True)
        for variation, subtitle in enumerate(("Prelude", "Pulse", "Echo", "Drift", "Round", "Coda")):
            track = f"study-{number}-{variation + 1}"
            record(OUT / f"{track}.m4a", notes, variation)
            songs.append(dict(id=track, name=f"{theme} {subtitle}", artist=artist,
                              artistId=f"ensemble-{number}", album=album, albumId=f"volume-{number}",
                              art=sleeve, duration=DURATION, language="instrumental",
                              tags=[theme, "Instrumental", "Chill" if number % 2 else "Electronic"],
                              links=[dict(rate=96, url=f"{track}.m4a")]))
    (OUT / "catalog.json").write_text(json.dumps({"songs": songs}, indent=2) + "\n")


if __name__ == "__main__":
    main()
