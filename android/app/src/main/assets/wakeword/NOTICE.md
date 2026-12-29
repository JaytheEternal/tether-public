# Hey Claude model files

These three files run Tether's "Hey Claude" wake word on the phone. They were made for Tether with
the scripts in `training/` (`hey_claude_data_kaggle.py`, then `hey_claude_release_kaggle.py`), and
contain none of openWakeWord's pre-trained model files.

| File | What it is | Made from |
|---|---|---|
| `melspectrogram.onnx` | Turns audio into mel frames | torchlibrosa (MIT), exported with openWakeWord's settings |
| `embedding_model.onnx` | Turns mel frames into speech features | Google's speech_embedding model (Apache 2.0), rebuilt the way openWakeWord's notebook does |
| `hey_claude.onnx` | Hears "hey claude" | Trained with openWakeWord's training code (Apache 2.0) on the data below |

## Training data and tools

- **Spoken "hey claude" and soundalike phrases:** synthetic voices from piper-sample-generator (MIT)
  with its en-us-libritts-high voice, trained on LibriTTS (CC BY 4.0).
- **Everyday English speech:** People's Speech, "clean" subset only (CC BY 4.0), MLCommons.
- **Other languages:** Multilingual LibriSpeech (CC BY 4.0), Spanish, French, German, Italian,
  Portuguese, Dutch and Polish.
- **Music, noise and talk:** MUSAN (CC BY 4.0 as a corpus). Only files that MUSAN's own notes list as
  public domain or plain CC BY were used; share-alike, non-commercial and no-derivatives files were
  left out.
- **Room echoes:** OpenSLR 28 simulated room impulse responses (Apache 2.0).

The model files are numbers learned from this data; no audio from it ships with Tether.

## Licences

- `hey_claude.onnx` and `melspectrogram.onnx`: same licence as Tether.
- `embedding_model.onnx`: Apache 2.0, a derivative of Google's speech_embedding
  (https://tfhub.dev/google/speech_embedding/1).
- openWakeWord (https://github.com/dscripka/openWakeWord) training and inference code: Apache 2.0.

Attribution for CC BY 4.0 data: People's Speech by MLCommons; Multilingual LibriSpeech by Pratap et
al.; MUSAN by Snyder, Chen and Povey; LibriTTS by Zen et al.
