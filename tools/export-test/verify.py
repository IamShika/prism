# Decodes every exported test file with ffmpeg and compares it with what went in. Used by run.sh.
import hashlib, json, subprocess, sys
import numpy as np

d = sys.argv[1]
fails = 0

def check(name, ok, detail=""):
    global fails
    print(("PASS  " if ok else "FAIL  ") + name + (f"  [{detail}]" if detail else ""))
    if not ok:
        fails += 1

def ffmpeg_decode(path, fmt):
    out = subprocess.run(["ffmpeg", "-v", "error", "-err_detect", "crccheck+explode", "-i", path, "-f", fmt, "-"],
                         capture_output=True)
    return out.stdout, out.stderr.decode()

def probe(path):
    out = subprocess.run(["ffprobe", "-v", "error", "-show_streams", "-show_format", "-of", "json", path], capture_output=True)
    return json.loads(out.stdout)

for line in open(f"{d}/manifest.tsv"):
    name, fname, fmt, rate, frames, exp, kind = line.rstrip("\n").split("\t")
    rate, frames = int(rate), int(frames)
    path = f"{d}/{fname}"
    info = probe(path)
    stream = info["streams"][0]

    if fmt.startswith("MP3"):
        out_rate = {8000: 44100, 22050: 44100, 88200: 44100, 96000: 48000}.get(rate, rate)
        check(f"{name}: MP3, stereo, {out_rate} Hz",
              stream["codec_name"] == "mp3" and stream["channels"] == 2 and int(stream["sample_rate"]) == out_rate,
              f'{stream["codec_name"]} {stream.get("channels")}ch {stream.get("sample_rate")}')
        br = int(info["format"]["bit_rate"])
        check(f"{name}: 320 kbps", 315000 <= br <= 325000 or frames < 4000, f"{br}")
        dur = float(info["format"]["duration"])
        # the file's own length includes the padding of its last MP3 frame (up to two frames); what players
        # actually play is checked below, by decoding
        check(f"{name}: right length", abs(dur - frames / rate) < 0.06, f"{dur:.3f}s vs {frames / rate:.3f}s")
        if kind == "f32":
            raw, err = ffmpeg_decode(path, "f32le")
            got = np.frombuffer(raw, dtype="<f4").astype(np.float64)
            want = np.frombuffer(open(f"{d}/{exp}", "rb").read(), dtype="<f4").astype(np.float64)
            n = min(len(got), len(want))
            check(f"{name}: decodes to the same length (within 1 frame of 1152)", abs(len(got) - len(want)) <= 2 * 1152, f"{len(got)//2} vs {len(want)//2}")
            # sound must line up (the file says how much encoder delay to skip) and match closely
            best = None
            for lag in range(-3, 4):
                a = got[max(0, 2 * lag):n] if lag >= 0 else got[:n + 2 * lag]
                b = want[:len(a)] if lag >= 0 else want[-2 * lag:-2 * lag + len(a)]
                m = min(len(a), len(b))
                noise = np.sum((a[:m] - b[:m]) ** 2)
                snr = 10 * np.log10(np.sum(b[:m] ** 2) / max(noise, 1e-12))
                if best is None or snr > best[1]:
                    best = (lag, snr)
            check(f"{name}: lines up with the original and sounds the same", best[0] == 0 and best[1] > 18, f"lag {best[0]}, SNR {best[1]:.1f} dB")
        continue

    check(f"{name}: right format", int(stream["sample_rate"]) == rate and stream["channels"] == 2 and
          stream["codec_name"] == {"WAV_16": "pcm_s16le", "WAV_24": "pcm_s24le", "WAV_32F": "pcm_f32le",
                                   "FLAC_16": "flac", "FLAC_24": "flac"}[fmt],
          f'{stream["codec_name"]} {stream.get("sample_rate")} Hz {stream.get("channels")}ch')
    want = open(f"{d}/{exp}", "rb").read()
    if kind == "s16":
        raw, err = ffmpeg_decode(path, "s16le")
        ok = raw == want
    elif kind == "s24":
        raw, err = ffmpeg_decode(path, "s32le")   # ffmpeg hands out 24-bit sound shifted up by 8
        got = np.frombuffer(raw, dtype="<i4") >> 8
        ok = np.array_equal(got, np.frombuffer(want, dtype="<i4"))
    else:
        raw, err = ffmpeg_decode(path, "f32le")
        ok = raw == want
    check(f"{name}: decodes bit-exact ({frames} frames)", ok and not err, err.strip()[:120] if err else ("" if ok else "samples differ"))

    if fmt.startswith("FLAC") and frames > 0:
        head = open(path, "rb").read(42)
        total = int.from_bytes(head[21:26], "big") & 0xFFFFFFFFF
        stored = head[26:42]
        # raw sound in the order a FLAC decoder hands it out, at the file's bit depth
        if kind == "s24":
            samples = np.frombuffer(want, dtype="<i4")
            data = b"".join(int(v).to_bytes(4, "little", signed=True)[:3] for v in samples) if len(samples) < 50000 else \
                   np.stack([(samples >> (8 * b)) & 0xFF for b in range(3)], axis=1).astype(np.uint8).tobytes()
        else:
            data = want
        check(f"{name}: STREAMINFO length and MD5", total == frames and hashlib.md5(data).digest() == stored,
              f"total {total} vs {frames}")

# every FLAC file passes the strictest decoder check, and size sanity
sizes = {}
for line in open(f"{d}/manifest.tsv"):
    f = line.split("\t")
    sizes[f[0]] = len(open(f"{d}/{f[1]}", "rb").read())
check("FLAC 16-bit music is smaller than WAV", sizes["music_flac16"] < sizes["music_wav16"] * 0.85, f'{sizes["music_flac16"]} vs {sizes["music_wav16"]}')
check("16-bit sound saved as FLAC 24 is no bigger than 5% over FLAC 16 (empty low bits cost nothing)",
      sizes["music16in24_flac24"] < sizes["music_flac16"] * 1.05, f'{sizes["music16in24_flac24"]} vs {sizes["music_flac16"]}')
check("Silence is tiny in FLAC", sizes["silence_flac16"] < 400, f'{sizes["silence_flac16"]} bytes')
raw = 44100 * 2 * 2   # 1 second of 16-bit stereo noise, as it is
check("Noise is not bloated by FLAC (stored as it is, 1% for headers)", sizes["noise_flac16"] < raw * 1.01, f'{sizes["noise_flac16"]} vs {raw}')

print()
print("ALL TESTS PASSED" if fails == 0 else f"{fails} TEST(S) FAILED")
sys.exit(1 if fails else 0)
