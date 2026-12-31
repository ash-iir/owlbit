<p align="center">
  <img src=".github/assets/banner.svg" alt="Owlbit: a coding agent that lives on your phone" width="100%">
</p>

<p align="center">
  <a href="https://github.com/ash-iir/owlbit/releases/latest"><img src="https://img.shields.io/github/v/release/ash-iir/owlbit?filter=v*&style=for-the-badge&label=Download%20APK&logo=android&logoColor=white&color=22C55E" alt="Download the latest APK"></a>
  &nbsp;
  <a href="https://github.com/ash-iir/owlbit/actions/workflows/build.yml"><img src="https://img.shields.io/github/actions/workflow/status/ash-iir/owlbit/build.yml?branch=main&style=for-the-badge&label=build" alt="Build status"></a>
  &nbsp;
  <img src="https://img.shields.io/badge/Android-10%2B%20·%20ARM64%20·%20x86__64-3B82F6?style=for-the-badge" alt="Android 10+, ARM64 and x86_64">
  &nbsp;
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-A855F7?style=for-the-badge" alt="MIT License"></a>
</p>

<p align="center">
  <b>Owlbit puts a full coding agent in your pocket.</b><br>
  Tell it what to build, watch it write and run the code, then keep the changes you like.<br>
  Everything runs on the phone: no laptop, no server, no remote machine.
</p>

<p align="center">
  <img src=".github/assets/screens/demo.gif" width="260" alt="Owlbit writing and running a Python script on a phone">
  &nbsp;
  <img src=".github/assets/screens/chat.png" width="200" alt="Chat with the agent's result">
  &nbsp;
  <img src=".github/assets/screens/review.png" width="200" alt="Review changed files">
  &nbsp;
  <img src=".github/assets/screens/plugins.png" width="200" alt="Plugins">
</p>
<p align="center"><sub>Real recording on a phone: Owlbit installs Python, writes the script and runs it. Sped up while it works.</sub></p>

<br>

## Why Owlbit

Most "AI coding" on a phone is a chat window that hands you snippets to copy somewhere else. Owlbit does the work
itself. It opens your project, edits files, installs what it needs, runs your tests and shows you exactly what
changed. You review it on the bus and keep it, or throw it away.

<table>
  <tr>
    <td width="50%" valign="top">
      <img src=".github/assets/icons/message-circle.svg" width="44" alt=""><br>
      <b>An agent that actually works</b><br>
      It reads your code, edits files, runs commands and searches the web. Free models work out of the box, or bring
      your own key for Claude, GPT, Gemini, OpenRouter and more.
    </td>
    <td width="50%" valign="top">
      <img src=".github/assets/icons/file-diff.svg" width="44" alt=""><br>
      <b>You stay in control</b><br>
      In Review mode every change waits for you as a clean diff. Keep it, discard it, or let Auto mode apply edits as
      they happen.
    </td>
  </tr>
  <tr>
    <td valign="top">
      <img src=".github/assets/icons/history.svg" width="44" alt=""><br>
      <b>Undo anything</b><br>
      Every turn saves a snapshot of your files. Revert any message and Owlbit rolls the chat, and your code if you
      want, back to that exact moment.
    </td>
    <td valign="top">
      <img src=".github/assets/icons/terminal.svg" width="44" alt=""><br>
      <b>A real dev environment</b><br>
      Python, Node.js, git, compilers: the agent installs what your project needs into the app's own private
      workspace and uses it like it would on a laptop.
    </td>
  </tr>
  <tr>
    <td valign="top">
      <img src=".github/assets/icons/users.svg" width="44" alt=""><br>
      <b>Co mode</b><br>
      Type <code>/co</code> and a coordinator splits a bigger task across several agents. A verifier checks the
      result, and a live view shows who is doing what.
    </td>
    <td valign="top">
      <img src=".github/assets/icons/puzzle.svg" width="44" alt=""><br>
      <b>Plugins</b><br>
      Connect MCP servers from a curated list or the official MCP Registry, add skills, and write your own rules for
      how the agent should work.
    </td>
  </tr>
  <tr>
    <td valign="top">
      <img src=".github/assets/icons/bell.svg" width="44" alt=""><br>
      <b>Keeps going in the background</b><br>
      Start a long task, lock your phone, and get a notification when it's done.
    </td>
    <td valign="top">
      <img src=".github/assets/icons/mic.svg" width="44" alt=""><br>
      <b>Voice</b> <sup>experimental</sup><br>
      Talk to the agent and hear the reply. Speech recognition runs offline, on the phone.
    </td>
  </tr>
</table>

## Get started

1. Download the latest **`Owlbit-v*-arm64.apk`** from [Releases](https://github.com/ash-iir/owlbit/releases/latest).
2. Open it on your phone. Android asks once to allow installs from your browser or file manager.
3. Open Owlbit, pick a model (the free ones need no account) and describe what you want to build.

Owlbit needs Android 10 or newer. Phones use `Owlbit-v*-arm64.apk`; emulators and Chromebooks use
`Owlbit-v*-x86_64.apk`. New versions install over old ones as long as both come from this page's releases.

Want automatic updates? Add `https://github.com/ash-iir/owlbit` to [Obtainium](https://github.com/ImranR98/Obtainium)
and it installs each new release for you.

## Feedback

Found a bug? [Open an issue](https://github.com/ash-iir/owlbit/issues/new/choose). Questions, ideas, or something
cool you built on your phone? Share it in [Discussions](https://github.com/ash-iir/owlbit/discussions).

## Your code stays yours

Projects, chats and settings live in the app's private storage, not on someone else's server. When you send a
message, the code and conversation it needs go only to the model provider you chose. Commands the agent runs have the
app's permissions, so keep real secrets out of your projects.

## Build it yourself

You need JDK 17+, Python 3, `curl`, `unzip`, and the Android build tools (`aapt2`, `d8`, `zipalign`, `apksigner`) on
your `PATH`.

```sh
./build.sh          # → build/Owlbit.apk
```

The first build downloads the Android platform jar and the prebuilt native runtime pinned in `runtime.lock`. A local
signing key is created in `~/.local/share/owlbit-signing/`; an APK signed with it can't update a release build, so
uninstall first when you switch. GitHub Actions builds every push and publishes a signed APK for every `v*` tag.

<details>
<summary>How it's put together</summary>
<br>

The app is plain Java with Android views: no AndroidX, no XML layouts, no Gradle. Under the hood it runs the open
source [OpenCode](https://opencode.ai) agent engine on [Bun](https://bun.sh), built for Android, as a child process,
reads its event stream and answers its permission prompts in the UI. The native runtime can be rebuilt on an ARM64
phone with `tools/pack.py`; the offline speech bridge is in `native/owlasr`. The app's source is in
`src/dev/pocketcode/studio`.

Tests:

```sh
javac -d build/tests tests/FilesTest.java src/dev/pocketcode/studio/Project.java
java -ea -cp build/tests dev.pocketcode.studio.FilesTest
```
</details>

## Credits

Owlbit is an independent project. It's built on [OpenCode](https://opencode.ai), [Bun](https://bun.sh),
[ripgrep](https://github.com/BurntSushi/ripgrep), ICU, [ONNX Runtime](https://onnxruntime.ai) and
[tinyasr](https://github.com/dkaraush/tinyasr), with [Lucide](https://lucide.dev) icons and the Google Sans Flex font.
Their licenses are in [`licenses/`](licenses) and in the app under Settings › Open source notices.

Owlbit itself is released under the [MIT License](LICENSE).

<p align="center"><br><img src=".github/assets/logo.svg" width="56" alt="Owlbit"></p>
