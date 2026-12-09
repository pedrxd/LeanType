# LeanType (Mistral)

This is not the LeanType project, and it is not meant to grow new features: it is a
personal fork of [LeanBitLab/LeanType](https://github.com/LeanBitLab/LeanType) that exists
for one reason, using the keyboard with my own [Mistral](https://mistral.ai) account.

- **Mistral for text**: proofread, rewrite and translate with the account's models.
- **Mistral for voice**: dictation, transcribed live by the realtime models while you speak.

## What this fork adds

### Mistral for text

- **Mistral as an AI provider**, next to Groq, Gemini and the OpenAI-compatible option:
  an API token, a model for proofreading and one for translation (empty to reuse the
  proofreading model).
- **The models come from the account** instead of a fixed list, with only the
  chat-capable ones offered for text. The settings start with the `mistral-small-latest`
  alias, which follows the newest version on its own.

### Mistral for voice

- **Live dictation with the realtime models**: the audio streams over a websocket while
  you speak and the text appears as it is recognized, not after an upload. The realtime
  model is the default voice model.
- **A configurable live text delay**: how much audio the model listens to before writing
  (240 ms reacts sooner, 480 ms is the recommended start, 2400 ms recognizes more
  accurately).
- **A fallback to the upload**: a live session that fails or produces nothing is still
  transcribed, from the finished recording, by the batch model.

### Better dictation, for every provider

- **The personal dictionary as dictation vocabulary** (opt-in): the words you added to
  the keyboard are sent along, ranked by how much you type them, so names and jargon
  come out right. Off by default, because the words leave the device with every
  dictation.
- **Opus encoding while recording**: the upload is compressed to Opus frame by frame
  while you speak, instead of a WAV built after you stop. If the device has no encoder
  or the encoding fails, the recording goes up as WAV.
- **Sentence-aware dictation**: a dictation that continues a sentence keeps its first
  word lowercase, one whose sentence goes on after the cursor does not close it with a
  period, and spacing already there is not doubled.

### The fork around it

- **Its own identity**, LeanType (Mistral) under `com.pedrxd.leantype`, so it installs
  beside the official keyboard instead of replacing it.
- **Its own pointers**: the fork's issues in the community screen, the GitHub row opening
  this repository, and Check for updates reading this fork's releases.

Everything else is upstream code, taken as is from the official releases, and it installs
as its own app beside the official keyboard.

**The LeanType project — its features, documentation and downloads — lives at
[LeanBitLab/LeanType](https://github.com/LeanBitLab/LeanType).**

The APK of this fork is in its [releases](https://github.com/pedrxd/LeanType/releases)
(`standard-release` only).
