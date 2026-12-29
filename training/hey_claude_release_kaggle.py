INNER = r'''# Tether "Hey Claude", step 2 of 2: train the release model on openly licensed data.
# Reads step 1's output (notebook tether-hey-claude-data): our own melspectrogram.onnx and
# embedding_model.onnx, negative features, false-wake validation features, background sound and
# room echoes. Positive clips come from the LibriTTS Piper voice (MIT code, CC BY 4.0 data).
# Trains four variants on the same features, scores each the way the app listens, and keeps the
# one that hears the phrase most while staying near the dev model's false-wake rate.
import json, os, subprocess, sys, time, glob, shutil, pathlib
import numpy as np
WORK = "/kaggle/tmp/oww"; OUT = "/kaggle/working"
os.makedirs(WORK, exist_ok=True); os.chdir(WORK)
T0 = time.time()
def log(msg): print(f"[{(time.time()-T0)/60:6.1f} min] {msg}", flush=True)
def sh(cmd, ok_fail=False):
    log("$ " + cmd); r = subprocess.run(cmd, shell=True)
    if r.returncode and not ok_fail: raise SystemExit(f"failed ({r.returncode}): {cmd}")
    return r.returncode
sh("nvidia-smi --query-gpu=name,memory.total --format=csv", ok_fail=True)
sh("df -h /kaggle/tmp /kaggle/working", ok_fail=True)

# 1. Step 1's data, and our helper models in place of openWakeWord's
found = glob.glob("/kaggle/input/**/data_report.json", recursive=True)
if not found: raise SystemExit("step 1 output not attached")
D = os.path.dirname(found[0]); data_report = json.load(open(found[0]))
log(f"data from {D}: {json.dumps(data_report['sources'])}")
import openwakeword
res = pathlib.Path(openwakeword.__file__).parent / "resources" / "models"; res.mkdir(parents=True, exist_ok=True)
for n in ("melspectrogram.onnx", "embedding_model.onnx"): shutil.copy(f"{D}/{n}", res / n)
sh(f"tar -xf {D}/background.tar"); sh(f"tar -xf {D}/rirs.tar")
log(f"background clips {len(os.listdir('background'))}, room echoes {len(os.listdir('rirs'))}")
share = {"peoples_speech": 480, "mls": 160, "musan_music": 192, "musan_noise": 64, "musan_speech": 128}
negs = {k: f"{D}/neg_{k}.npy" for k in share if os.path.exists(f"{D}/neg_{k}.npy")
        and np.load(f"{D}/neg_{k}.npy", mmap_mode="r").shape[0] > 2000}
if not negs: raise SystemExit("no negative features")
tot = sum(share[k] for k in negs)
per_class = {k: int(round(1024 * share[k] / tot)) for k in negs}
log(f"negative sources per batch: {per_class}")

# 2. Clips and features
import yaml
base = yaml.safe_load(open("openWakeWord/examples/custom_model.yml"))
base.update({
    "model_name": "hey_claude",
    "target_phrase": ["hey claude"],
    "custom_negative_phrases": ["hey cloud", "hey clyde", "hey claudia", "claude", "hey clod", "hey claw",
                                "hey google", "hey glad", "hey called", "okay cloud", "hey clara", "hey chloe",
                                "hey crowd", "hey lord", "play loud", "hey cody"],
    "n_samples": 50000, "n_samples_val": 3000, "tts_batch_size": 50, "augmentation_batch_size": 16,
    "augmentation_rounds": 2, "steps": 50000, "layer_size": 32, "model_type": "dnn",
    "target_false_positives_per_hour": 0.2, "max_negative_weight": 1500,
    "piper_sample_generator_path": "./piper-sample-generator", "output_dir": "./main",
    "rir_paths": ["./rirs"], "background_paths": ["./background"], "background_paths_duplication_rate": [1],
    "false_positive_validation_data_path": f"{D}/val_features.npy",
    "feature_data_files": negs,
    "batch_n_per_class": dict(per_class, adversarial_negative=50, positive=50),
})
os.makedirs("main", exist_ok=True)
yaml.safe_dump(base, open("main.yml", "w"))
TRAIN = f"{sys.executable} openWakeWord/openwakeword/train.py --training_config"
sh(f"{TRAIN} main.yml --generate_clips"); log("clips made")
sh(f"{TRAIN} main.yml --augment_clips"); log("clips turned into features")

# 3. Train the variants on the same features
variants = {
    "a": {"layer_size": 32, "target_false_positives_per_hour": 0.2},
    "b": {"layer_size": 64, "target_false_positives_per_hour": 0.5},
    "c": {"layer_size": 64, "target_false_positives_per_hour": 0.5,
          "batch_n_per_class": dict(per_class, adversarial_negative=50, positive=100)},
    "d": {"layer_size": 96, "target_false_positives_per_hour": 1.0, "max_negative_weight": 1000},
}
feat_dir = os.path.abspath("main/hey_claude")
models = {}
for v, change in variants.items():
    if (time.time() - T0) / 3600 > 4.3: log(f"skipping variant {v}: out of time"); continue
    cfg = dict(base, **change, output_dir=f"./v_{v}")
    os.makedirs(f"v_{v}", exist_ok=True)
    if not os.path.exists(f"v_{v}/hey_claude"): os.symlink(feat_dir, f"v_{v}/hey_claude")
    yaml.safe_dump(cfg, open(f"v_{v}.yml", "w"))
    sh(f"{TRAIN} v_{v}.yml --train_model", ok_fail=True)  # the last tflite step fails; the .onnx comes first
    if os.path.exists(f"v_{v}/hey_claude.onnx"):
        models[v] = f"v_{v}/hey_claude.onnx"; shutil.copy(models[v], f"{OUT}/hey_claude_{v}.onnx")
    log(f"variant {v}: {'done' if v in models else 'no model'}")
if not models: raise SystemExit("no model was produced")

# 4. Score every variant the way the app listens (threshold 0.5, 2.5 s between wakes)
import onnxruntime as ort, openwakeword.utils as owu, soundfile as sf
pos = np.load(f"{feat_dir}/positive_features_test.npy").astype(np.float32)
adv = np.load(f"{feat_dir}/negative_features_test.npy").astype(np.float32)
val = np.load(f"{D}/val_features.npy", mmap_mode="r")
val_hours = val.shape[0] * 0.08 / 3600
F = owu.AudioFeatures()
clips = sorted(glob.glob(f"{feat_dir}/positive_test/*.wav"))[:1500]
rng = np.random.default_rng(0)
raw = []
for c in clips:
    x, sr = sf.read(c, dtype="int16")
    if sr != 16000:
        from scipy.signal import resample_poly
        x = (resample_poly(x.astype(np.float32), 16000, sr)).astype(np.int16)
    raw.append(x)
L = 16000 + max(len(x) for x in raw) + 8000
clean = np.stack([np.concatenate([rng.normal(0, 30, 16000).astype(np.int16), x,
                                  np.zeros(L - 16000 - len(x), np.int16)]) for x in raw])
clean_emb = F.embed_clips(clean, batch_size=64)  # (N, frames, 96)
log(f"clean clips {clean_emb.shape}, adversarial {adv.shape}, noisy positives {pos.shape}, validation {val_hours:.1f} h")

def scorer(path):
    s = ort.InferenceSession(path, providers=["CPUExecutionProvider"]); i = s.get_inputs()[0]
    span = i.shape[1]; fixed = isinstance(i.shape[0], int)
    def run(x):
        x = np.ascontiguousarray(x, dtype=np.float32)
        if not fixed: return s.run(None, {i.name: x})[0].ravel()
        return np.concatenate([s.run(None, {i.name: x[k:k + 1]})[0].ravel() for k in range(len(x))])
    return run, span

table = {}
for v, path in models.items():
    run, span = scorer(path)
    r = {}
    ps = run(pos[:, -span:]); av = run(adv[:, -span:])
    cs = np.array([run(np.stack([e[j:j + span] for j in range(0, e.shape[0] - span + 1)])).max() for e in clean_emb])
    for th in (0.3, 0.5, 0.7):
        r[f"noisy_heard_{th}"] = round(float((ps >= th).mean()), 3)
        r[f"clean_heard_{th}"] = round(float((cs >= th).mean()), 3)
        r[f"soundalike_wakes_{th}"] = round(float((av >= th).mean()), 3)
    wakes = {0.3: 0, 0.5: 0, 0.7: 0}; last = {k: -10**9 for k in wakes}
    for st in range(0, val.shape[0] - span, 50000):
        seg = np.asarray(val[st:min(st + 50000 + span, val.shape[0])], dtype=np.float32)
        sc = run(np.stack([seg[j:j + span] for j in range(0, seg.shape[0] - span)]))
        for j, value in enumerate(sc):
            for th in wakes:
                if value >= th and st + j - last[th] > 31: wakes[th] += 1; last[th] = st + j
    for th in wakes: r[f"false_wakes_per_hour_{th}"] = round(wakes[th] / val_hours, 3)
    table[v] = r; log(f"variant {v}: {json.dumps(r)}")

ok = {v: r for v, r in table.items() if r["false_wakes_per_hour_0.5"] <= 0.6}
pick = (max(ok, key=lambda v: (ok[v]["noisy_heard_0.5"], -ok[v]["false_wakes_per_hour_0.5"])) if ok
        else min(table, key=lambda v: table[v]["false_wakes_per_hour_0.5"]))
shutil.copy(models[pick], f"{OUT}/hey_claude.onnx")
for n in ("melspectrogram.onnx", "embedding_model.onnx"): shutil.copy(f"{D}/{n}", f"{OUT}/{n}")
s = ort.InferenceSession(f"{OUT}/hey_claude.onnx"); i = s.get_inputs()[0]
report = {"picked": pick, "variants": {v: dict(variants[v], **table[v]) for v in table},
          "input_shape": i.shape, "validation_hours": round(val_hours, 2),
          "data": data_report["sources"], "licences": data_report.get("licences", {}),
          "voice": "piper-sample-generator (MIT) en-us-libritts-high, trained on LibriTTS (CC BY 4.0)",
          "minutes": round((time.time() - T0) / 60, 1)}
json.dump(report, open(f"{OUT}/report.json", "w"), indent=1)
log("picked " + pick + ": " + json.dumps(table[pick]))
'''

# Kaggle bootstrap: Python 3.11 venv for openWakeWord's training stack (as in the dev run).
import os, subprocess, sys, time
WORK = "/kaggle/tmp/oww"; os.makedirs(WORK, exist_ok=True); os.chdir(WORK)
T0 = time.time()
def sh(cmd):
    print(f"[{(time.time()-T0)/60:6.1f} min] $ {cmd}", flush=True)
    r = subprocess.run(cmd, shell=True)
    if r.returncode: raise SystemExit(f"failed ({r.returncode}): {cmd}")
PY = "/kaggle/tmp/py311/bin/python"
sh("apt-get install -y -qq espeak-ng > /dev/null || (apt-get update -qq && apt-get install -y -qq espeak-ng > /dev/null)")
sh("pip install -q uv")
sh("uv venv -q -p 3.11 /kaggle/tmp/py311")
pip = f"uv pip install -q -p {PY}"
sh(f"{pip} torch==2.4.1 torchaudio==2.4.1 --index-url https://download.pytorch.org/whl/cu121")
sh(f"{pip} espeak-phonemizer webrtcvad mutagen torchinfo torchmetrics 'speechbrain==0.5.14' "
   "'audiomentations==0.33.0' 'torch-audiomentations==0.11.0' acoustics pronouncing deep-phonemizer "
   "onnx onnxruntime 'datasets==2.14.6' 'pyarrow==14.0.2' 'numpy<2' 'scipy==1.11.4' soundfile librosa tqdm pyyaml "
   "scikit-learn requests 'setuptools<70'")
sh("git clone -q https://github.com/dscripka/openWakeWord")
sh(f"{pip} -e ./openWakeWord --no-deps")
sh("git clone -q https://github.com/dscripka/piper-sample-generator")
sh("wget -q -O piper-sample-generator/models/en-us-libritts-high.pt "
   "https://github.com/rhasspy/piper-sample-generator/releases/download/v1.0.0/en-us-libritts-high.pt")
open("check.py", "w").write(
    "import sys, importlib; sys.path.insert(0, 'piper-sample-generator')\n"
    "bad = []\n"
    "for m in ['torch', 'webrtcvad', 'generate_samples', 'openwakeword.data', 'openwakeword.utils',\n"
    "          'torchinfo', 'torchmetrics', 'onnx', 'yaml', 'espeak_phonemizer']:\n"
    "    try: importlib.import_module(m)\n"
    "    except Exception as e: bad.append(f'{m}: {e!r}')\n"
    "print('\\n'.join(bad) or 'all imports ok'); sys.exit(1 if bad else 0)\n")
sh(f"{PY} check.py")
open("train_inner.py", "w").write(INNER)
sh(f"{PY} -u train_inner.py")
