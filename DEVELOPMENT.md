# Development

How to build, test, and change Transmogrifier.

## Requirements

- Android Studio (its bundled JDK is used for Gradle builds)
- Android SDK; the app targets SDK 37, minimum SDK 26

## Building

Open the project in Android Studio and run the `app` configuration, or build from the command line:

```bash
./gradlew build
```

`build` compiles, runs unit tests, Android Lint, and ktlint. To check or fix formatting only:

```bash
./gradlew ktlintCheck
./gradlew ktlintFormat
```

ktlint uses the `android_studio` code style: no trailing commas, lines of at most 100 characters.

## Release builds

Release builds are minified with R8 (`optimization { enable = true }`). Both LLM SDKs, and the adapters that call OkHttp directly, must keep working under minification, so test a release build on a device or emulator after changing how an SDK is used or changing keep rules.

- Keep rules go in `app/src/main/keepRules/*.keep`.
- Don't set `optimization.packageScope`: a partial scope made R8 break the Kotlin standard library at runtime.
- R8 needs the 4 GiB Gradle heap set in `gradle.properties`.

To install a minified release without changing the build, sign it with the debug keystore:

```bash
./gradlew assembleRelease \
  -Pandroid.injected.signing.store.file="$HOME/.android/debug.keystore" \
  -Pandroid.injected.signing.store.password=android \
  -Pandroid.injected.signing.key.alias=androiddebugkey \
  -Pandroid.injected.signing.key.password=android
adb install -r app/build/outputs/apk/release/app-release.apk
```

In PowerShell, quote each `-P` argument.

### Signing and publishing

`app/build.gradle.kts` signs the release build when `keystore.properties` exists in the project root; without it, `assembleRelease` produces an unsigned APK. The file holds `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`. It and `*.jks`/`*.keystore` are git-ignored, so never commit them. Back up the keystore: updates must be signed with the same key.

Pushing a `v*` tag runs `.github/workflows/release.yml`, which checks that the tag matches `versionName`, builds and verifies the signed APK, and attaches it to a new GitHub release. It needs these repository secrets:

| Secret | Value |
| --- | --- |
| `SIGNING_KEYSTORE_BASE64` | The keystore, base64-encoded (PowerShell: `[Convert]::ToBase64String([IO.File]::ReadAllBytes("path\to\release.jks"))`) |
| `SIGNING_STORE_PASSWORD` | Keystore password |
| `SIGNING_KEY_ALIAS` | Key alias |
| `SIGNING_KEY_PASSWORD` | Key password |

To release: bump `versionCode` and `versionName`, verify the build, commit on the `release/*` branch, merge to `master` with `--no-ff`, create an annotated tag `vX.Y.Z`, and run `git push origin master --follow-tags`.

## Tests

- **Unit tests** (`app/src/test`) run with `./gradlew build` or `./gradlew testDebugUnitTest`. Provider tests replay SSE fixtures from `app/src/test/resources/fixtures`, so they don't need API keys or a server.
- **Instrumented tests** (`app/src/androidTest`) load fixture sites in a real `WebView`. Run them locally on an emulator, not in CI.

Generate debug unit-test coverage with:

```bash
./gradlew :app:createDebugUnitTestCoverageReport
```

The HTML report is at `app/build/reports/coverage/test/debug/index.html`; the JaCoCo XML report is at `app/build/reports/coverage/test/debug/report.xml`.

`connectedAndroidTest` uninstalls the app afterwards, which erases its data, including saved API keys. To keep the data, install and run the tests yourself:

```bash
./gradlew assembleDebug assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w io.github.jambolo.transmogrifier.test/androidx.test.runner.AndroidJUnitRunner
```

## CI

GitHub Actions (`.github/workflows/ci.yml`) runs the build and tests on every push to `master`, `develop`, and `release/**` and on every pull request. ktlint runs on pull requests.

A separate release workflow publishes signed APKs for `v*` tags; see [Signing and publishing](#signing-and-publishing).

CI also generates debug unit-test coverage and uploads the XML report to Codecov. Configure the repository in Codecov and save its upload token as the GitHub Actions secret `CODECOV_TOKEN`. Upload failures fail the build job. Instrumented-test coverage is not included.

## Architecture

| Package | Responsibility |
| --- | --- |
| `ui` | Compose screens, view models, navigation |
| `settings` | Connections to AI services (provider, server address, model), API keys, limits |
| `llm` | Provider-neutral `LlmProvider` interface, with `anthropic` and `openai` adapters over the official SDKs and `gemini` and `chatcompletions` adapters over OkHttp |
| `agent` | Generation loop (`AgentEngine`), system prompt, tool definitions and executor |
| `project` | Project storage: files, metadata, conversation history |
| `runtime` | In-app browser (`SiteBrowser`, `RunnerActivity`) and console capture |

Dependencies are wired by hand in `AppContainer`, which also makes the adapter for each connection (`AppContainer.connect`). Fake implementations (`FakeLlmProvider`, `FakeProjectStore`, `FakeGenerationEngine`, `FakeSettingsRepository`) back the Compose previews and tests.

Key invariants:

- Conversation history is stored per provider in that provider's own wire format, as opaque append-only JSON. Never translate it between providers or edit it: Claude's thinking blocks must round-trip unchanged.
- The model changes the generated site only through tools (`list_files`, `read_file`, `write_file`, `edit_file`, `delete_file`). `Workspace` rejects absolute paths, `..`, disallowed extensions, and over-limit writes, and these rejections go back to the model as error tool results.
- API keys are encrypted with an Android Keystore AES-GCM key, saved per connection, and never leave `settings` and `llm`. Server addresses aren't secrets and are kept in `settings.json`.
- A server's address lives only in `settings.json`, never in a project or a backup. A project names a connection by ID, and the ID only selects among the user's own connections that speak the project's format, so an imported archive can't send a saved key anywhere.
- The generated app runs in the `:runner` process, which never builds `AppContainer`. It is served over `https://` on a per-project origin, with no file or content access and no `addJavascriptInterface`. Requests outside that origin are blocked, both by request interception and by a Content Security Policy header. With "Let apps use the network" on (Advanced settings, passed to the runner as an intent extra), https `fetch`/WebSocket/image/media requests pass; remote scripts, styles, fonts, and plain http stay blocked. Uncaught errors and speech requests reach the app through web message listeners limited to the site's origin.
- The system prompt and tool definitions must stay byte-identical between requests so prompt caching hits.

### Design notes

- **Generated apps:** a static site in `site/` with the entry point `index.html`, relative paths, and no build step. `Workspace` allows `.html`, `.css`, `.js`, `.mjs`, `.json`, `.svg`, `.txt`, and `.md`, with limits of depth 6, 100 files, 512 KiB per file, and 4 MiB in total.
- **Storage:** each project lives in `filesDir/projects/<id>/` (`project.json`, `transcript.jsonl`, `conversation.json`, `site/`). Settings are in DataStore (`settings.json`). If the Keystore key is lost, the saved API key is cleared and must be entered again. Settings saved before connections (one key and model per provider) are migrated to the built-in connections when read (`StoredSettings.migrated`).
- **Connections:** `ProviderId` is a wire format, and a `Connection` in the settings is one service that speaks it: an ID, a name, the provider (`protocol`), a server address, the model for new apps, and the key's last four characters. Claude, ChatGPT, and Gemini each have one built-in connection with a fixed ID (`anthropic`, `openai`, `gemini`), shared with the desktop app; an `OPENAI_COMPATIBLE` server, hosted or local, is a connection the user adds, with a UUID, and there can be any number. A project records its provider and, for a server, the connection's ID (`Project.connection`, omitted otherwise); `Settings.connectionFor` resolves it, and a project without an ID uses its provider's only connection. An ID means nothing on another install, and a removed server leaves its apps' IDs dangling: the engine then records `PROVIDER_UNAVAILABLE`, and the user moves the app with *Change AI service* (`ProjectStore.setService`, also offered as *Choose AI service* under that notice), which keeps the conversation unless the provider changes. A new app's connection and model are chosen in the New app dialog, which starts with `lastConnection`; a site-only import asks the same way (`ProjectsViewModel.pendingServiceChoice`), but only when more than one connection is ready.
- **Cleartext:** local model servers are usually plain http at an address only the user knows, so `network_security_config.xml` permits cleartext for the app. Generated apps don't gain http from it: the runner blocks every request outside its origin by interception and the CSP.
- **Export and import:** `ProjectArchive` writes two kinds of zip, which the app offers in the share menu: each export replaces the previous one in `cacheDir/exports/`, the only folder the `FileProvider` (`res/xml/file_paths.xml`) shares, and only the app the user picks gets read access. Import uses the system file picker. *Export app files* holds only the site, at the zip's root, ready to host anywhere; it is separate from the backup so that publishing a site never publishes the conversation. *Back up* holds `manifest.json` (`format` and `version`), `project.json`, `transcript.jsonl`, `conversation.json`, and the site under `site/`. Import accepts either kind and always creates a new project ID, so the app's saved browser data (localStorage, IndexedDB) starts empty; that data isn't exported. Archives are untrusted: the zip is read into memory with limits on file count and size, OS junk files (`__MACOSX`, dotfiles) are skipped, every site file goes through `Workspace`, and a failed import deletes the new project. The history is copied unchanged. A backup's conversation can be dropped on import (the transcript then ends with an `IMPORTED_WITHOUT_CONVERSATION` notice), in case a conversation can't be continued on another install. *Reset conversation* (`ProjectStore.resetConversation`) deletes `conversation.json` the same way, keeps the site and transcript, and appends a `CONVERSATION_RESET` notice; the next request announces the app's name again, and any instructions or network setting, since a new `Conversation` has delivered none of them. A site-only zip takes its name from the file, and its connection and model are chosen as for a new app (asked only when more than one connection is ready); if all its files are in one folder, that folder is the site.
- **The system prompt never changes.** Editing it changes the prefix of every existing Claude conversation, which `prefix_mismatch_behavior: "error"` rejects. Instructions for all apps, the network setting, and the app's name ride on the next user text instead, and `Conversation` records what was last delivered. This is why the prompt still describes network access as blocked.
- **Generation loop:** `AgentEngine` saves the input it is about to send as `pending` before each turn, so Stop, a failure, or the step limit can resume with **Continue**. Only complete turns are appended. Tool calls from a turn cut off by `max_tokens` or a refusal are never run. SDK retries are off; the engine retries rate limits, server errors, and network failures after 2, 5, and 15 seconds.
- **Claude:** each beta header is sent only to models that accept it. `pause_turn` maps to `StopReason.PAUSED`, and the engine resumes with `TurnInput(resume = true)`.
- **OpenAI:** requests replay the history statelessly (`store: false`) as a raw JSON tree, because a typed round-trip adds fields under R8. `OpenAiRequests.params` drops null fields from the copy it sends: output items carry `status: null`, which OpenAI rejects as input. The stored history keeps them. `*codex*` model IDs are deprecated, so the model list is filtered to the coding families.
- **Gemini:** requests go to the streaming `generateContent` API over OkHttp, and the history is its `contents`. Streamed text parts are joined, but a part with a `thoughtSignature` is stored exactly as sent and never joined to another, because the signature is only valid for that part. A function call without an `id` gets one from its position in the history (`call_<content>_<part>`), and a function response repeats its call's name and `id`, found in the model's last turn. Responses go in a content of their own, ahead of any user text. A turn without output adds no model content, since a content must have parts. `thinkingLevel` is sent only to Gemini 3 and later, and effort above high maps to `high`.
- **OpenAI-compatible and local servers:** one adapter, `chatcompletions`, for every server the user adds. It speaks the Chat Completions format to the connection's address, which request paths are appended to (so it usually ends in `/v1`); the API key is optional and sent as a bearer token when saved. The request holds only `model`, `messages`, `tools`, and `stream`: effort, the output limit, and usage options are left out because some servers reject them. The adapter tolerates common departures from the format: tool calls without IDs or all at index 0, arguments sent as an object, and `stop` as the finish reason of a tool turn. Arguments that aren't a JSON object are stored as `{}`, because servers parse every replayed call. Reasoning text isn't stored, so a service that requires it back during a tool loop won't work. This provider has no default model, so a server is ready for new apps only once a model is saved (`Connection.isReady`).
- **SDKs:** `minSdk` is 26 instead of using core library desugaring, because both SDKs use `java.time`. Both ship consumer R8 rules. The only app rule they need is the `-dontwarn` in `sdk.keep`.
- **Provider fixtures:** the SSE fixtures are written by hand to the documented wire format, so they can miss what the live API really sends. After changing a provider, run a real generation on a minified build.

### Adding an LLM provider

Providers are adapters behind `LlmProvider`, and each SDK or wire format stays inside its own `llm` subpackage. To add one:

1. Add a constant, with its default model, to `ProviderId`. If the user must supply its address, set `usesEndpoint`; otherwise give it a built-in connection in `Connection.BUILT_IN`.
2. Implement `LlmProvider` in a new `llm/<name>/` package, or reuse an existing adapter if the wire format is the same. Map the service's errors to `LlmException`, and store history in the provider's own wire format.
3. Add its arm to `AppContainer.adapter`.
4. Add its display name and key source in `ui/Labels.kt`; the compiler flags any that are missing.

A provider constructed with `enabled = false` keeps its code and tests but isn't offered in Settings, and existing projects that use it get a "provider unavailable" notice instead of generating.
