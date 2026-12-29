# Trains Tether's "Hey Claude" wake word with openWakeWord on a Kaggle GPU (internet on).
# Output: /kaggle/working/hey_claude.onnx, plus a short score check of the finished model.
# The two openWakeWord feature models it trains against are NOT bundled in Tether's public app.
import json, os, subprocess, sys, time, glob, shutil

WORK = "/kaggle/tmp/oww" if os.path.isdir("/kaggle") else os.path.abspath("oww")
OUT = "/kaggle/working" if os.path.isdir("/kaggle/working") else os.path.abspath(".")
os.makedirs(WORK, exist_ok=True); os.chdir(WORK)  # the bootstrap cloned the code here
T0 = time.time()

def log(msg): print(f"[{(time.time()-T0)/60:6.1f} min] {msg}", flush=True)
def sh(cmd, ok_fail=False):
    log("$ " + cmd)
    r = subprocess.run(cmd, shell=True)
    if r.returncode and not ok_fail: raise SystemExit(f"failed ({r.returncode}): {cmd}")
    return r.returncode

log(f"python {sys.version.split()[0]}")
sh("nvidia-smi --query-gpu=name,memory.total --format=csv", ok_fail=True)
sh("df -h /kaggle/tmp /kaggle/working", ok_fail=True)

# 1. Tools are installed by the bootstrap (Python 3.11 venv); fetch openWakeWord's feature models
import openwakeword.utils as owu
owu.download_models()  # openWakeWord's melspectrogram and embedding models, used for training features
log("tools ready")

# 2. Data: room echoes, background sound, and negative speech features
import numpy as np, scipy.io.wavfile, datasets
os.makedirs("mit_rirs", exist_ok=True)
rir = datasets.load_dataset("davidscripka/MIT_environmental_impulse_responses", split="train", streaming=True)
for i, row in enumerate(rir):
    a = row["audio"]; scipy.io.wavfile.write(f"mit_rirs/{i}.wav", 16000, (np.array(a["array"]) * 32767).astype(np.int16))
log(f"room echoes: {len(os.listdir('mit_rirs'))}")

os.makedirs("background_clips", exist_ok=True)
from huggingface_hub import hf_hub_download
import io, soundfile as sf, pyarrow.parquet as pq
from scipy.signal import resample_poly
def get(repo, name):
    log(f"downloading {repo}/{name}")
    return hf_hub_download(repo, name, repo_type="dataset", local_dir=".")
# AudioSet's balanced set (CC BY 4.0), as parquet: about 2,000 ten-second clips per file
n = 0
for part in ("00", "01"):
    t = pq.read_table(get("agkphysics/AudioSet", f"data/bal_train/{part}.parquet"), columns=["audio"])
    for a in t.column("audio").to_pylist():
        try:
            x, sr = sf.read(io.BytesIO(a["bytes"]), dtype="float32")
            if x.ndim > 1: x = x.mean(axis=1)
            if sr != 16000: x = resample_poly(x, 16000, sr)
            sf.write(f"background_clips/as_{n}.wav", x, 16000, subtype="PCM_16"); n += 1
        except Exception:
            pass
    del t
if len(os.listdir("background_clips")) < 50: raise SystemExit("too little background audio")
log(f"background clips: {len(os.listdir('background_clips'))}")

get("davidscripka/openwakeword_features", "openwakeword_features_ACAV100M_2000_hrs_16bit.npy")
get("davidscripka/openwakeword_features", "validation_set_features.npy")
log("negative features ready")

# 3. Train
import yaml
cfg = yaml.safe_load(open("openWakeWord/examples/custom_model.yml"))
cfg.update({
    "model_name": "hey_claude",
    "target_phrase": ["hey claude"],
    "custom_negative_phrases": ["hey cloud", "hey clyde", "hey claudia", "claude", "hey clod",
                                "hey google", "hey glad", "hey called", "okay cloud"],
    "n_samples": 30000, "n_samples_val": 2000, "tts_batch_size": 50,
    "augmentation_rounds": 1, "steps": 50000, "layer_size": 32, "model_type": "dnn",
    "target_false_positives_per_hour": 0.2, "max_negative_weight": 1500,
    "piper_sample_generator_path": "./piper-sample-generator", "output_dir": "./hey_claude",
    "rir_paths": ["./mit_rirs"], "background_paths": ["./background_clips"],
    "background_paths_duplication_rate": [1],
    "false_positive_validation_data_path": "./validation_set_features.npy",
    "feature_data_files": {"ACAV100M_sample": "./openwakeword_features_ACAV100M_2000_hrs_16bit.npy"},
    "batch_n_per_class": {"ACAV100M_sample": 1024, "adversarial_negative": 50, "positive": 50},
})
yaml.safe_dump(cfg, open("hey_claude.yml", "w"))
train = f"{sys.executable} openWakeWord/openwakeword/train.py --training_config hey_claude.yml"
sh(train + " --generate_clips"); log("clips made")
sh(train + " --augment_clips"); log("clips augmented and turned into features")
sh(train + " --train_model", ok_fail=True)  # the final tflite step can fail; the .onnx is saved before it

# 4. Hand over the model and check it
onnx = glob.glob("hey_claude/**/hey_claude.onnx", recursive=True) + glob.glob("hey_claude*.onnx")
if not onnx: raise SystemExit("no hey_claude.onnx was produced")
shutil.copy(onnx[0], f"{OUT}/hey_claude.onnx")
try:
    import onnxruntime as ort
    s = ort.InferenceSession(f"{OUT}/hey_claude.onnx")
    i = s.get_inputs()[0]; log(f"model input {i.name} {i.shape}")
    pos = np.load(glob.glob("hey_claude/**/positive_features_test.npy", recursive=True)[0])[:500].astype(np.float32)
    neg = np.load("validation_set_features.npy")
    span = i.shape[1] if isinstance(i.shape[1], int) else pos.shape[1]
    idx = np.random.default_rng(0).choice(len(neg) - span, 3000, replace=False)
    negw = np.stack([neg[j:j + span] for j in idx]).astype(np.float32)
    score = lambda x: np.concatenate([s.run(None, {i.name: x[k:k + 1]})[0].ravel() for k in range(len(x))])
    ps, ns = score(pos[:, -span:]), score(negw)
    report = {"input_shape": i.shape, "minutes": round((time.time() - T0) / 60, 1)}
    for th in (0.3, 0.5, 0.7):
        report[f"heard_at_{th}"] = round(float((ps >= th).mean()), 3)
        report[f"false_wakes_at_{th}_of_3000"] = int((ns >= th).sum())
    json.dump(report, open(f"{OUT}/report.json", "w"), indent=1)
    log(json.dumps(report))
except Exception as e:
    log(f"model saved; the score check failed: {e!r}")
