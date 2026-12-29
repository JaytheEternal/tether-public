INNER = r'''# Tether "Hey Claude", step 1 of 2: openly licensed helper models and training audio.
# Runs on Kaggle (internet on) inside the Python 3.11 venv the bootstrap below makes.
#
# Makes, in /kaggle/working:
#   melspectrogram.onnx   our own export of the fixed log-mel settings (torchlibrosa, MIT)
#   embedding_model.onnx  our own conversion of Google's speech_embedding model (Apache 2.0)
#   neg_*.npy             negative training features, shape (N, 16, 96), one file per source
#   val_features.npy      false-wake validation features, shape (T, 96)
#   background.tar        background sound clips for mixing (16 kHz wav)
#   rirs.tar              simulated room echoes (16 kHz wav)
#   data_report.json      sources, licences, hours and the checks below
#
# Sources (all allow commercial use):
#   People's Speech "clean" (CC BY 2.0-4.0), Multilingual LibriSpeech (CC BY 4.0),
#   MUSAN (CC BY 4.0), OpenSLR 28 simulated room impulse responses (Apache 2.0).
import os, sys, time, json, glob, io, subprocess, random, tarfile, zipfile, shutil
WORK = "/kaggle/tmp/oww"; OUT = "/kaggle/working"
os.makedirs(WORK, exist_ok=True); os.chdir(WORK)
T0 = time.time()
DEADLINE_H = float(os.environ.get("DATA_DEADLINE_H", "3.0"))  # stop adding audio after this

def log(msg): print(f"[{(time.time()-T0)/60:6.1f} min] {msg}", flush=True)
def sh(cmd, ok_fail=False):
    log("$ " + cmd); r = subprocess.run(cmd, shell=True)
    if r.returncode and not ok_fail: raise SystemExit(f"failed ({r.returncode}): {cmd}")
    return r.returncode
def hours_left(): return DEADLINE_H - (time.time() - T0) / 3600

report = {"sources": {}, "checks": {}, "licences": {
    "melspectrogram.onnx": "exported here from torchlibrosa (MIT) with openWakeWord's settings",
    "embedding_model.onnx": "converted here from Google speech_embedding (Apache 2.0)",
    "peoples_speech_clean": "CC BY 2.0/2.5/3.0/4.0 (MLCommons/peoples_speech, clean config)",
    "multilingual_librispeech": "CC BY 4.0 (facebook/multilingual_librispeech)",
    "musan": "CC BY 4.0 corpus (OpenSLR 17, via huseinzol05/musan-mirror); only public-domain and plain CC BY files used",
    "openslr28_simulated_rirs": "Apache 2.0 (OpenSLR 28, simulated part only, via EaseZh/rirs_noises)"}}
def save_report(): json.dump(report, open(f"{OUT}/data_report.json", "w"), indent=1)

sh("nvidia-smi --query-gpu=name,memory.total --format=csv", ok_fail=True)
sh("df -h /kaggle/tmp /kaggle/working", ok_fail=True)
import numpy as np, torch, requests
os.makedirs("ours", exist_ok=True); os.makedirs("orig", exist_ok=True)

# ---------------------------------------------------------------- 1. melspectrogram.onnx
import librosa, torchlibrosa as tl
def power_to_db(self, input):  # torch version of librosa.power_to_db, as in openWakeWord's notebook
    ref_value = self.ref
    log_spec = 10.0 * torch.log(torch.clamp(input, min=self.amin, max=np.inf)) / torch.log(torch.tensor(10))
    log_spec -= 10.0 * torch.log(torch.maximum(torch.tensor(self.amin), torch.tensor(ref_value))) / torch.log(torch.tensor(10))
    if self.top_db is not None:
        log_spec = torch.clamp(log_spec, min=log_spec.max() - self.top_db, max=np.inf)
    return log_spec
tl.stft.LogmelFilterBank.power_to_db = power_to_db
def export_mel(path, top_db):
    m = torch.nn.Sequential(
        tl.Spectrogram(center=False, n_fft=512, hop_length=160, win_length=400),
        tl.LogmelFilterBank(n_fft=512, sr=16000, n_mels=32, fmin=60, fmax=3800, is_log=True, top_db=top_db)).eval()
    torch.onnx.export(m, torch.empty(1, 32000).uniform_(-1, 1), path, opset_version=12,
                      input_names=["input"], output_names=["output"],
                      dynamic_axes={"input": {0: "batch_size", 1: "samples"}, "output": {0: "time"}})
export_mel("ours/mel_topdb80.onnx", 80.0)
export_mel("ours/mel_notopdb.onnx", None)
log("melspectrogram exports made")

# ---------------------------------------------------------------- 2. embedding_model.onnx
os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
import tensorflow as tf, tensorflow_hub as hub
cands = [os.path.dirname(p) for p in glob.glob("/kaggle/input/**/saved_model.pb", recursive=True)
         + glob.glob("/kaggle/input/**/tfhub_module.pb", recursive=True)]
src = cands[0] if cands else "https://tfhub.dev/google/speech_embedding/1"
log(f"Google speech_embedding from {src}")
report["checks"]["google_model_source"] = src
google = hub.KerasLayer(src, trainable=False)
_ = google(tf.zeros((1, 12400)))

def MyLeakyReLU(alpha=0.20000000298023224 * 2):
    return lambda x: tf.keras.backend.maximum(alpha * x / 2, x)
def bn_act(x):
    x = tf.keras.layers.BatchNormalization()(x); x = MyLeakyReLU()(x)
    return tf.maximum(x, -0.4000000059604645)
class CenterAround(tf.keras.constraints.Constraint):
    def __init__(self, ref_value): self.ref_value = ref_value
    def __call__(self, w): return w - tf.reduce_mean(w, axis=(0, 1)) + self.ref_value
C2 = tf.keras.layers.Conv2D
inputs = tf.keras.Input((76, 32, 1))
x = tf.keras.layers.ZeroPadding2D((0, 1))(inputs)
x = C2(24, (3, 3), use_bias=False, kernel_constraint=CenterAround(0.0), activation="relu", padding="valid")(x); x = bn_act(x)
x = C2(24, (1, 3), use_bias=False, padding="same")(x); x = bn_act(x)
x = C2(24, (3, 1), use_bias=False, padding="valid")(x); x = bn_act(x)
x = tf.keras.layers.MaxPool2D((2, 2), (2, 2), padding="valid")(x)
x = C2(48, (1, 3), use_bias=False, padding="same")(x); x = bn_act(x)
x = C2(48, (3, 1), use_bias=False, padding="valid")(x); x = bn_act(x)
x = C2(48, (1, 3), use_bias=False, padding="same")(x); x = bn_act(x)
x = C2(48, (3, 1), use_bias=False, padding="valid")(x); x = bn_act(x)
x = tf.keras.layers.MaxPool2D((1, 2), (1, 2), padding="same")(x)
x = C2(72, (1, 3), use_bias=False, padding="same")(x); x = bn_act(x)
x = C2(72, (3, 1), use_bias=False, padding="valid")(x); x = bn_act(x)
x = C2(72, (1, 3), use_bias=False, padding="same")(x); x = bn_act(x)
x = C2(72, (3, 1), use_bias=False, padding="valid")(x); x = bn_act(x)
x = tf.keras.layers.MaxPool2D((2, 2), (2, 2), padding="valid")(x)
x = C2(96, (1, 3), use_bias=False, padding="same")(x); x = bn_act(x)
x = C2(96, (3, 1), use_bias=False, padding="valid")(x); x = bn_act(x)
x = C2(96, (1, 3), use_bias=False, padding="same")(x); x = bn_act(x)
x = C2(96, (3, 1), use_bias=False, padding="valid")(x); x = bn_act(x)
x = tf.keras.layers.MaxPool2D((1, 2), (1, 2), padding="valid")(x)
x = C2(96, (1, 3), use_bias=False, padding="same")(x); x = bn_act(x)
x = C2(96, (3, 1), use_bias=False, padding="valid")(x); x = bn_act(x)
x = C2(96, (1, 3), use_bias=False, padding="same")(x); x = bn_act(x)
x = C2(96, (3, 1), use_bias=False, padding="valid")(x); x = bn_act(x)
x = tf.keras.layers.MaxPool2D((2, 2), (2, 2), padding="valid")(x)
x = C2(96, (3, 1), use_bias=False, padding="valid")(x)
model = tf.keras.Model(inputs=inputs, outputs=x)
gw = google.get_weights()
log(f"Google weights: {len(gw)} arrays; ours needs {len(model.get_weights())}")
model.set_weights(gw)
model.layers[2].set_weights([CenterAround(0.0)(model.layers[2].weights[0])])
import tf2onnx
tf2onnx.convert.from_keras(model, input_signature=(tf.TensorSpec((None, 76, 32, 1), tf.float32, name="input_1"),),
                           opset=13, output_path="ours/embedding_model.onnx")
log("embedding_model.onnx converted")

# ---------------------------------------------------------------- 3. check against openWakeWord's files
import onnxruntime as ort
log(f"onnxruntime providers: {ort.get_available_providers()}")
for name in ("melspectrogram.onnx", "embedding_model.onnx"):
    r = requests.get(f"https://github.com/dscripka/openWakeWord/releases/download/v0.5.1/{name}", timeout=120)
    r.raise_for_status(); open(f"orig/{name}", "wb").write(r.content)
def sess(p): return ort.InferenceSession(p, providers=["CPUExecutionProvider"])
rng = np.random.default_rng(0)
# speech-like test audio: a chirp with noise and silence, int16 scale as openWakeWord feeds it
t = np.arange(48000) / 16000
test = (np.sin(2 * np.pi * (200 + 900 * t) * t) * 8000 + rng.normal(0, 600, t.size))
test[20000:26000] *= 0.01
test = test.astype(np.float32)[None]
so = sess("orig/melspectrogram.onnx"); mo = so.run(None, {so.get_inputs()[0].name: test})[0]
best = None
for cand in ("ours/mel_topdb80.onnx", "ours/mel_notopdb.onnx"):
    m = sess(cand).run(None, {"input": test})[0]
    d = float(np.abs(m.squeeze() - mo.squeeze()).max()) if m.squeeze().shape == mo.squeeze().shape else 1e9
    report["checks"][f"mel_max_diff_{os.path.basename(cand)}"] = d
    log(f"{cand}: shape {m.shape} vs {mo.shape}, max diff {d:.5f}")
    if best is None or d < best[1]: best = (cand, d)
shutil.copy(best[0], "ours/melspectrogram.onnx")
mel = (mo.squeeze() / 10 + 2).astype(np.float32)
wins = np.stack([mel[i:i + 76] for i in range(0, mel.shape[0] - 76, 8)])[..., None]
eo = sess("orig/embedding_model.onnx").run(None, {"input_1": wins})[0].squeeze()
eu = sess("ours/embedding_model.onnx").run(None, {"input_1": wins})[0].squeeze()
d = float(np.abs(eo - eu).max()); c = float(np.corrcoef(eo.ravel(), eu.ravel())[0, 1])
report["checks"]["embedding_max_diff"] = d; report["checks"]["embedding_corr"] = c
log(f"embedding: max diff {d:.6f}, correlation {c:.6f}")
save_report()
if c < 0.95: raise SystemExit("our embedding model does not match; stopping before the audio work")
for name in ("melspectrogram.onnx", "embedding_model.onnx"):
    shutil.copy(f"ours/{name}", f"{OUT}/{name}")
shutil.rmtree("orig")  # openWakeWord's own files are only used for the check above

# ---------------------------------------------------------------- 4. feature extraction
import openwakeword.utils as owu
import soundfile as sf
from scipy.signal import resample_poly
from multiprocessing import Pool
gpu = "CUDAExecutionProvider" in ort.get_available_providers()
F = owu.AudioFeatures(melspec_model_path="ours/melspectrogram.onnx",
                      embedding_model_path="ours/embedding_model.onnx",
                      device="gpu" if gpu else "cpu", ncpu=4)
log(f"features on {F.onnx_execution_provider}")
CH = 16000 * 20  # 20 s chunks -> 241 embeddings each
BATCH = 32
t1 = time.time(); _ = F.embed_clips((rng.normal(0, 3000, (BATCH, CH))).astype(np.int16), batch_size=BATCH)
speed = BATCH * 20 / (time.time() - t1)
log(f"embedding speed: {speed:.0f} s of audio per second")
report["checks"]["embed_speed_x_realtime"] = speed

os.makedirs("background", exist_ok=True)
bg_count = [0]
def maybe_background(a, prefix, p):
    if len(a) >= 16000 * 10 and random.random() < p:
        s = random.randint(0, len(a) - 160000)
        sf.write(f"background/{prefix}_{bg_count[0]}.wav", a[s:s + 160000], 16000, subtype="PCM_16"); bg_count[0] += 1

class Sink:
    """Collects audio, embeds it in 20 s chunks, and writes float32 features."""
    def __init__(self, name, flat=False):
        self.name, self.flat = name, flat
        self.path = f"{WORK}/{name}.f32"; self.fo = open(self.path, "wb")
        self.buf, self.blen, self.chunks, self.secs, self.rows = [], 0, [], 0.0, 0
    def add(self, a):
        self.secs += len(a) / 16000; self.buf.append(a); self.blen += len(a)
        while self.blen >= CH:
            cat = np.concatenate(self.buf); self.chunks.append(cat[:CH]); rest = cat[CH:]
            self.buf, self.blen = [rest], len(rest)
            if len(self.chunks) == BATCH: self.flush()
    def flush(self):
        if not self.chunks: return
        E = F.embed_clips(np.stack(self.chunks), batch_size=len(self.chunks))
        if self.flat: W = E.reshape(-1, 96)
        else:
            k = E.shape[1] // 16; W = E[:, :k * 16].reshape(-1, 16, 96)
        W.astype(np.float32).tofile(self.fo); self.rows += W.shape[0]; self.chunks = []
    def close(self, out_name):
        self.flush(); self.fo.close()
        shape = (self.rows, 96) if self.flat else (self.rows, 16, 96)
        src = np.memmap(self.path, dtype=np.float32, mode="r", shape=shape)
        dst = np.lib.format.open_memmap(f"{OUT}/{out_name}", mode="w+", dtype=np.float32, shape=shape)
        for i in range(0, self.rows, 100000): dst[i:i + 100000] = src[i:i + 100000]
        dst.flush(); del dst, src; os.remove(self.path)
        info = {"hours": round(self.secs / 3600, 2), "rows": self.rows, "file": out_name}
        report["sources"][self.name] = info; save_report(); log(f"{self.name}: {info}")

def decode(blobs):
    out = []
    for b in blobs:
        try:
            x, sr = sf.read(io.BytesIO(b), dtype="float32", always_2d=True); x = x.mean(axis=1)
        except Exception:
            try: x, sr = librosa.load(io.BytesIO(b), sr=None, mono=True)
            except Exception: continue
        if sr != 16000: x = resample_poly(x, 16000, sr)
        out.append((np.clip(x, -1, 1) * 32767).astype(np.int16))
    return out

from huggingface_hub import hf_hub_download, list_repo_files
import pyarrow.parquet as pq
def parquet_blobs(path):
    pf = pq.ParquetFile(path)
    for b in pf.iter_batches(batch_size=48, columns=["audio"]):
        yield [a["bytes"] for a in b.column(0).to_pylist() if a and a.get("bytes")]
def hf_get(repo, name):
    return hf_hub_download(repo, name, repo_type="dataset", local_dir="hfcache")
pool = Pool(3)
def feed(sink, repo, files, hours, bg_prefix=None, bg_p=0.0):
    for name in files:
        if sink.secs >= hours * 3600 or hours_left() <= 0: break
        try: p = hf_get(repo, name)
        except Exception as e: log(f"skip {name}: {e!r}"); continue
        for arrays in pool.imap(decode, parquet_blobs(p)):
            for a in arrays:
                sink.add(a)
                if bg_prefix: maybe_background(a, bg_prefix, bg_p)
            if sink.secs >= hours * 3600 or hours_left() <= 0: break
        os.remove(p)
        log(f"  {sink.name}: {sink.secs/3600:.1f} h after {name}")

# ---------------------------------------------------------------- 5. validation set (false wakes)
PS = "MLCommons/peoples_speech"
ps_files = list_repo_files(PS, repo_type="dataset")
val = Sink("validation", flat=True)
feed(val, PS, sorted(f for f in ps_files if f.startswith("clean/validation-")), hours=6.5)

# ---------------------------------------------------------------- 6. room echoes (OpenSLR 28, simulated only)
# OpenSLR's own servers are slow from Kaggle, so the Hugging Face copy of the same zip comes first.
def fetch(urls, dest):
    for u in urls:
        if sh(f"timeout 900 wget -q -c -O {dest} {u}", ok_fail=True) == 0 and os.path.getsize(dest) > 1e6: return True
        log(f"download failed from {u}")
    return False
os.makedirs("rirs", exist_ok=True)
zpath = None
try: zpath = hf_get("EaseZh/rirs_noises", "rirs_noises.zip"); report["checks"]["rirs_source"] = "hf EaseZh/rirs_noises"
except Exception as e:
    log(f"HF copy of rirs_noises failed: {e!r}")
    if fetch(["https://www.openslr.org/resources/28/rirs_noises.zip", "https://us.openslr.org/resources/28/rirs_noises.zip"],
             "rirs_noises.zip"): zpath = "rirs_noises.zip"; report["checks"]["rirs_source"] = "openslr.org"
if zpath:
    z = zipfile.ZipFile(zpath)
    sims = [n for n in z.namelist() if "simulated_rirs" in n and n.endswith(".wav")]
    random.seed(0); pick = random.sample(sims, min(1200, len(sims)))
    for i, n in enumerate(pick):
        x, sr = sf.read(io.BytesIO(z.read(n)), dtype="float32", always_2d=True)
        sf.write(f"rirs/sim_{i}.wav", x[:, 0], sr, subtype="PCM_16")
    lic = [n for n in z.namelist() if n.lower().endswith(("readme", "license", "readme.txt", "license.txt"))]
    report["checks"]["rirs_zip_notes"] = {n: z.read(n).decode("utf8", "replace")[:600] for n in lic[:3]}
    z.close(); os.remove(zpath)
report["sources"]["openslr28_simulated_rirs"] = {"files": len(os.listdir("rirs"))}
log(f"room echoes: {len(os.listdir('rirs'))}"); save_report()
if len(os.listdir("rirs")) < 100: raise SystemExit("too few room echoes")
sh(f"tar -cf {OUT}/rirs.tar rirs")

# ---------------------------------------------------------------- 7. MUSAN: music, noise, speech
# The audio comes from a Hugging Face copy of the original musan.tar.gz (fast from Kaggle). Each
# folder's own LICENSE file decides which files are used: only public domain or plain CC BY,
# never share-alike, non-commercial or no-derivatives.
import re
MU_LIC = "FluidInference/musan"            # per-folder LICENSE files (same text as in the tar)
MU_TAR = ("huseinzol05/musan-mirror", "musan.tar.gz")
lic_files = [f for f in list_repo_files(MU_LIC, repo_type="dataset") if f.endswith("/LICENSE")]
bad = re.compile(r"\bSA\b|share[- ]?alike|\bNC\b|non-?commercial|\bND\b|no-?deriv", re.I)
ID = re.compile(r"(?:music|noise|speech)-[a-z-]+-\d{4}")
allowed_ids, folder_ok, lic_summary = set(), set(), {}
for lf in lic_files:
    d = os.path.dirname(lf)
    text = open(hf_get(MU_LIC, lf), encoding="utf8", errors="replace").read()
    if not ID.search(text):  # one note for the whole folder
        if not bad.search(text): folder_ok.add(d)
        lic_summary[d] = "whole folder ok" if d in folder_ok else "whole folder dropped"; continue
    n_ok = n_bad = 0
    for blk in re.split(r"={10,}", text):
        ids = set(ID.findall(blk))
        if bad.search(blk): n_bad += len(ids)
        elif re.search(r"public domain|CC BY|CC-BY|Attribution", blk, re.I): allowed_ids |= ids; n_ok += len(ids)
    lic_summary[d] = {"allowed": n_ok, "dropped": n_bad}
log(f"MUSAN licence check: {json.dumps(lic_summary)}")
report["checks"]["musan_licence_check"] = lic_summary; save_report()
tar_path = hf_get(*MU_TAR)
log(f"musan.tar.gz downloaded: {os.path.getsize(tar_path)/1e9:.1f} GB")
sinks = {k: Sink(f"musan_{k}") for k in ("music", "noise", "speech")}
held = Sink("musan_heldout", flat=True)
n_file, used, skipped = 0, {}, {}
with tarfile.open(tar_path, "r|gz") as tar:
    for m in tar:
        low = m.name
        if not (m.isfile() and low.endswith(".wav")): continue
        parts = low.split("/")
        if len(parts) < 4 or parts[1] not in sinks: continue
        kind, d, stem = parts[1], "/".join(parts[1:3]), os.path.basename(low)[:-4]
        if not (d in folder_ok or stem in allowed_ids):
            skipped[d] = skipped.get(d, 0) + 1; continue
        used[d] = used.get(d, 0) + 1
        x, sr = sf.read(io.BytesIO(tar.extractfile(m).read()), dtype="float32", always_2d=True)
        x = x.mean(axis=1)
        if sr != 16000: x = resample_poly(x, 16000, sr)
        a = (np.clip(x, -1, 1) * 32767).astype(np.int16); n_file += 1
        if n_file % 10 == 0 and kind != "speech" and held.secs < 3.5 * 3600:
            held.add(a); continue
        sinks[kind].add(a)
        if kind == "noise":
            if len(a) >= 160000: maybe_background(a, "noise", 1.0)
            elif len(a) >= 16000: sf.write(f"background/noise_s{n_file}.wav", a, 16000, subtype="PCM_16")
        if kind == "music":
            for _ in range(2): maybe_background(a, "music", 1.0)
os.remove(tar_path)
report["checks"]["musan_files_used"] = used; report["checks"]["musan_files_skipped_for_licence"] = skipped
log(f"MUSAN used {used}, skipped {skipped}")
for k, s in sinks.items(): s.close(f"neg_musan_{k}.npy")
# held-out music and noise join the validation set
held.flush(); held.fo.close()
extra = np.fromfile(held.path, dtype=np.float32); os.remove(held.path)
val.flush(); val.fo.write(extra.tobytes()); val.rows += extra.size // 96; val.secs += held.secs
report["sources"]["musan_heldout_in_validation_hours"] = round(held.secs / 3600, 2)
val.close("val_features.npy")

# ---------------------------------------------------------------- 8. other languages (MLS) and People's Speech
MLS = "facebook/multilingual_librispeech"
mls = Sink("mls")
mls_files = list_repo_files(MLS, repo_type="dataset")
for lang in ("spanish", "french", "german", "italian", "portuguese", "dutch", "polish"):
    first = sorted(f for f in mls_files if f.startswith(f"{lang}/train-"))[:1]
    feed(mls, MLS, first, hours=mls.secs / 3600 + 5.5)
mls.close("neg_mls.npy")

ps = Sink("peoples_speech")
train_files = sorted(f for f in ps_files if f.startswith("clean/train-"))
random.seed(1); random.shuffle(train_files)
log(f"People's Speech clean train shards: {len(train_files)}; time left {hours_left():.2f} h")
feed(ps, PS, train_files, hours=220, bg_prefix="speech", bg_p=0.02)
ps.close("neg_peoples_speech.npy")
pool.close()

report["sources"]["background_clips"] = len(os.listdir("background"))
sh(f"tar -cf {OUT}/background.tar background")
report["minutes"] = round((time.time() - T0) / 60, 1); save_report()
sh(f"ls -la {OUT}; du -sh {OUT}", ok_fail=True)
log("done")
'''

# Kaggle bootstrap: a Python 3.11 venv (openWakeWord's stack and TensorFlow 2.15 predate Kaggle's 3.13).
import os, subprocess, sys, time, glob
WORK = "/kaggle/tmp/oww"; os.makedirs(WORK, exist_ok=True); os.chdir(WORK)
T0 = time.time()
def sh(cmd, env=None):
    print(f"[{(time.time()-T0)/60:6.1f} min] $ {cmd}", flush=True)
    r = subprocess.run(cmd, shell=True, env=env)
    if r.returncode: raise SystemExit(f"failed ({r.returncode}): {cmd}")
PY = "/kaggle/tmp/py311/bin/python"
sh("pip install -q uv")
sh("uv venv -q -p 3.11 /kaggle/tmp/py311")
pip = f"uv pip install -q -p {PY}"
sh(f"{pip} torch==2.4.1 --index-url https://download.pytorch.org/whl/cu121")
sh(f"{pip} 'tensorflow-cpu==2.15.1' 'tensorflow-hub==0.15.0' 'tf2onnx==1.16.1' 'onnx==1.16.2' 'protobuf==3.20.3' "
   "'onnxruntime-gpu==1.19.2' 'torchlibrosa==0.1.0' 'numpy<2' 'scipy==1.11.4' soundfile librosa tqdm requests "
   "scikit-learn 'pyarrow==14.0.2' huggingface_hub 'setuptools<70'")
sh("git clone -q https://github.com/dscripka/openWakeWord")
sh(f"{pip} -e ./openWakeWord --no-deps")
# let onnxruntime find the CUDA and cuDNN libraries that came with torch
libs = glob.glob("/kaggle/tmp/py311/lib/python3.11/site-packages/nvidia/*/lib")
env = dict(os.environ, LD_LIBRARY_PATH=":".join(libs + [os.environ.get("LD_LIBRARY_PATH", "")]))
open("check.py", "w").write(
    "import importlib, sys\nbad=[]\n"
    "for m in ['torch','tensorflow','tensorflow_hub','tf2onnx','onnx','onnxruntime','torchlibrosa','librosa',"
    "'soundfile','pyarrow','huggingface_hub','openwakeword.utils']:\n"
    "    try: importlib.import_module(m)\n"
    "    except Exception as e: bad.append(f'{m}: {e!r}')\n"
    "import onnxruntime as ort; print('ort', ort.__version__, ort.get_available_providers())\n"
    "print('\\n'.join(bad) or 'all imports ok'); sys.exit(1 if bad else 0)\n")
sh(f"{PY} check.py", env)
open("data_inner.py", "w").write(INNER)
sh(f"{PY} -u data_inner.py", env)
