![Transmogrifier — Little apps. For right now.](docs/branding/assets/campaign/feature-graphic-1024x500.png)

[![CI](https://github.com/jambolo/Transmogrifier/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/jambolo/Transmogrifier/actions/workflows/ci.yml)
[![codecov](https://codecov.io/gh/jambolo/Transmogrifier/branch/master/graph/badge.svg)](https://codecov.io/gh/jambolo/Transmogrifier)

# Transmogrifier

**Little apps. For right now.**

Describe a scorekeeper for tonight, a checklist for the weekend, or another little app you would like to use. Transmogrifier makes it on your Android device. Open it in the built-in browser and ask for changes as you go. Your apps stay until you delete them.

Apps are written by the AI service you connect in Settings:

| Service | Works with |
| --- | --- |
| **Claude** | Anthropic API |
| **ChatGPT** | OpenAI API |
| **Gemini** | Google AI Studio (Gemini API) |
| **Other hosted services** | OpenRouter, Groq, Together AI, Fireworks AI, Mistral, DeepSeek, xAI, Cerebras, and any other service that accepts OpenAI's chat completions format |
| **Local models** | Ollama, LM Studio, llama.cpp, vLLM, Jan, and any other server with an OpenAI-compatible address, on this device or your network |

You can add as many hosted services and local models as you like, and choose among them for each app. A hosted service needs your own API key, and requests are billed to that account. There is no sign-in with a Claude, ChatGPT, or Gemini subscription. A local model needs no key and costs nothing to use. With an OpenAI-compatible service or a local model, choose a model that supports tool calling.

## Requirements

- An Android phone or tablet running Android 8.0 or later.
- One AI service: an API key from the [Claude Console](https://console.anthropic.com/), the [OpenAI Platform](https://platform.openai.com/api-keys), [Google AI Studio](https://aistudio.google.com/apikey), or an OpenAI-compatible service, or a local model server that this device can reach.

## Using the app

### Set up

1. On first launch, the app opens **Settings**, with a card for each AI service.
   - **Claude**, **ChatGPT**, or **Gemini**: paste your API key, tap **Save**, then **Check connection**. A passing check shows how many models the key can use. The **Model for new apps** has a default; after a check you can choose another.
   - **Another hosted service or a local model**: tap **Add a service or local model**, choose yours to fill in its **Name** and usual **Server address**, or type them, and tap **Save**. For a server on another computer, replace `localhost` with that computer's address on your network, such as `http://192.168.1.20:11434/v1`. The service gets a card of its own. Save an API key there if the service needs one; a local server usually doesn't. Tap **Check connection**, then choose the **Model for new apps** from the server's models. **Edit** and **Remove** are on each card.
2. The defaults are ready to use. Open **Advanced settings** to adjust:
   - **Thinking effort**: how much the model reasons before answering. More thinking can take longer and cost more. OpenAI-compatible services and local models use their own setting.
   - **Steps per request**: how many steps the model may take for one request before it pauses.
   - **Reply limit (tokens)**: the length limit for each model reply. These limits are not spending limits. OpenAI-compatible services and local models set their own reply limit.
   - **Instructions for all apps**: standing instructions the model follows in every app, such as "Use large text". Changes apply from each app's next request.

### Create an app

1. On the projects screen, tap **New app** and give it a name. If more than one AI service is ready, choose the one that will make the app; the dialog starts with the service your last new app used. The **Model** is the service's model for new apps, and you can enter another. Each app keeps its service and model.
2. Describe what you want, for example "a tip calculator with a slider", or tap an example to fill the request box. Tap the send arrow (**Make app**) when ready.
3. The chat shows the model's progress as it writes the files, along with the token usage for each step. The **Files** tab lists the generated files, and tapping one opens a read-only view of its code.
4. Send follow-up prompts, such as "make the button blue", to change the app.

**Stop** interrupts a generation. After a stop, an error, or the step limit, **Continue** picks up where it left off.

### Run an app

Tap **Open app** to open the app in the built-in browser. In the toolbar:

- **Chat** returns to the chat.
- **Reload** loads the app again, including any changes.
- **Error details** shows the app's log. A badge counts the errors.
- **Try to fix it**, in the error panel, returns to the chat and asks the model to fix the errors.

After a run with errors, the chat's **Try to fix it** button also sends them to the model. This sends error details and relevant app context to your AI service; usage charges apply.

### Manage apps

Use the buttons next to each app on the projects screen to rename or delete it. The model uses your app's name, and picks up a new name on your next request. Each app keeps the service and model it was created with until you change them.

The **⋮** button on each app has:

- **Export app files**: shares a zip of the app alone, ready to host anywhere.
- **Back up**: shares a zip of the app with its conversation.
- **Change AI service**: moves the app to another service or model. The app and its files are kept. The conversation continues, unless the new service is a different kind (Claude, ChatGPT, Gemini, or an OpenAI-compatible server), which resets it.
- **Reset conversation**: forgets the conversation and keeps the app and its files. Use it when requests outgrow your AI service's token limits (Groq's free tier, say) or changes keep going wrong. The AI service starts again from the app's files.

**Import app**, in the **⋮** menu at the top of the projects screen, opens either kind of zip as a new app. A backup can be imported with or without its conversation, and keeps the service and model it was made with. A zip of app files alone doesn't say what made it: if more than one AI service is ready, you choose the service and model, as for a new app.

An app whose service isn't set up on this device, such as a backup of an app made with a server you haven't added here, offers **Choose AI service** in its chat before it can be changed.

## Privacy and safety

- API keys are encrypted with a key held in the Android Keystore and stored only on the device. Each is sent only to the service it belongs to; a key saved for an OpenAI-compatible service or a local model is sent to the address you entered. Use an https address for a hosted service: a key sent to a plain http address can be read on the network.
- Generated apps run in a separate process that never loads the API keys.
- Generated apps can't use the network by default: requests to other sites are blocked. The "Let apps use the network" checkbox in Advanced settings lets them fetch data from, and show images and media from, other https sites. Plain http, remote scripts, styles, and fonts, and form posts stay blocked. Links to other sites open in your regular browser, after you confirm.
- Each generated app has its own storage, so apps can't read each other's saved data.

## Building from source

See [DEVELOPMENT.md](DEVELOPMENT.md).

## License

[MIT](LICENSE)
