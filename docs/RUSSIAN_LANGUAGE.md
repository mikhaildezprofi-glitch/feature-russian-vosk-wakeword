# Russian language behavior

The app keeps three language controls separate:

- **UI language** controls menus and settings labels.
- **Vosk wake-word model language** controls the local wake-word recognizer and its default wake phrases.
- **Hermes response language** controls the language requested from the Hermes Agent API.

## Hermes API behavior

The Hermes API client now adds a Russian-default system instruction in both supported modes:

- Chat Completions: adds a `system` message to the `messages` array.
- Runs API: sends the same policy through the documented `instructions` field, while retaining the user input and conversation message history.

Existing system messages are preserved. The instruction asks Hermes to answer naturally in Russian by default, while allowing another language when the user explicitly requests it or addresses the assistant in that language. Code, identifiers, product names, and necessary technical terms should remain unchanged.

The instruction is sent only by `HermesApiServerClient`; it does not rewrite prompts sent to OpenClaw Gateway or unrelated backends.

## Speech output

The Android native TTS voice selector is separate from the Hermes language instruction. It lists voices exposed by the selected installed Android TTS engine for the selected speech language. Selecting a Russian voice requires that the device's TTS engine has Russian voice data installed.

## Validation boundary

Unit tests cover the request-body construction for both Hermes API modes. No successful CI run or live Hermes server test is claimed until the branch's CI checks complete.
