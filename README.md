# Owlbit

A coding agent for Android phones. Owlbit runs the [OpenCode](https://opencode.ai) engine on the phone itself, so you
can chat with an agent that reads, writes and runs code in your projects without a laptop, a server or a Linux
container.

It needs an ARM64 phone with Android 10 or newer.

## Install

Download the latest `Owlbit-v*.apk` from [Releases](https://github.com/ash-iir/owlbit/releases) and open it on the
phone. Android will ask you to allow installs from your browser or file manager.

Updates install over the previous version as long as both come from this repository's releases. A build you sign
yourself can't update a release build (Android checks the signature), so uninstall first if you switch.

## What it does

- **Chats with an agent** that edits files, runs commands and searches the web. Free OpenCode models work out of the
  box; add your own keys for Anthropic, OpenAI, Google, OpenRouter and other providers.
- **Review before keeping.** In Review mode the agent works on a copy of the project and you accept or discard its
  changes. Auto and Yolo modes apply them directly.
- **History and revert.** Every turn saves a snapshot of the project's files. Revert any message to roll back the
  chat, and optionally the files, to the moment before it.
- **A real developer workspace.** The agent can install packages (Python, Node.js, git, compilers and more) into the
  app's own private environment and use them.
- **Co mode** (`/co <task>`): a coordinator splits a task between several agents, a verifier checks the result, and a
  live view shows who is doing what.
- **Plugins**: MCP servers (from a curated list or the official MCP Registry), skills and custom instructions.
- **Background runs** with a notification, so a long task keeps going when you leave the app.
- **Voice** (experimental): talk to the agent and hear the reply. Speech recognition runs offline on the phone.

## Privacy

Projects, chats and settings stay in the app's private storage. When you send a message, the relevant code, command
output and conversation go to the model provider you picked, so keep secrets out of your projects. Commands the agent
runs have the app's permissions, including network access.

## Building

You need JDK 17+, Python 3, `curl`, `unzip`, and the Android build tools (`aapt2`, `d8`, `zipalign`, `apksigner`) on
your `PATH`. Then:

```sh
./build.sh
```

The APK lands in `build/Owlbit.apk`. The first build downloads the Android platform jar and the prebuilt native
runtime pinned in `runtime.lock` (Bun, the OpenCode engine, ripgrep, ICU, ONNX Runtime and the speech bridge, all
built for Android ARM64). It also creates a local signing key in `~/.local/share/owlbit-signing/`.

On an ARM64 phone with Termux and the matching packages installed, `build.sh` rebuilds the runtime from those packages
with `tools/pack.py` instead of downloading it. The speech bridge's source is in `native/owlasr`.

GitHub Actions builds every push and attaches a signed APK to a release for every `v*` tag (`.github/workflows`).

Tests:

```sh
javac -d build/tests tests/FilesTest.java src/dev/pocketcode/studio/Project.java
java -ea -cp build/tests dev.pocketcode.studio.FilesTest
```

## How it fits together

The app is plain Java with Android views: no AndroidX, no XML layouts, no Gradle. It starts the OpenCode CLI under Bun
as a child process, talks to it over its JSON event stream, and answers its permission prompts and questions in the
UI. The source is in `src/dev/pocketcode/studio`.

## Credits

Owlbit is an independent project and isn't affiliated with OpenCode. It bundles OpenCode, Bun, ripgrep, ICU,
ONNX Runtime and tinyasr, uses Lucide icons and the Google Sans Flex font. Their licenses are in `licenses/` and in
the app under Settings › About › Open source notices.
