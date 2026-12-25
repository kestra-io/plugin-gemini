# How to use the Gemini plugin

Call Google Gemini models for text, chat, multimodal, structured output, typed decision, and video generation tasks.

## Authentication

Set `apiKey` to your Gemini API key. Store it in a [secret](https://kestra.io/docs/concepts/secret).

All tasks accept an optional `proxy` property. Set `type: HTTP` (the default is `DIRECT`, which is rejected when an `address` is set) together with `address` and `port`. For an authenticated proxy, add `username` and `password` for Basic authentication. `type: SOCKS` is supported without authentication. In Vertex AI mode (`VideoGeneration`), the Google OAuth token refresh also goes through the proxy.

## Tasks

Choose the task that matches your input and output shape. `TextCompletion` sends a single text prompt and returns a response — use it for simple, one-shot generation. `ChatCompletion` supports multi-turn conversations with a message history. `MultimodalCompletion` accepts both text and images in the same prompt, making it the right choice when your input includes visual data.

`StructuredOutputCompletion` returns a JSON response conforming to a schema you define — use it when downstream tasks need a predictable data structure rather than free-form text. `VideoGeneration` generates a video from a text description.

`Decide` answers typed questions about a text or a file with a Gemini Decision model. Each answer is a yes/no probability, a choice or a score, so use it to route or gate a flow with `Switch` or `If`. Set `mimeType` when `input` is the Kestra storage URI of a file. The Decisions API is pre-GA (`v1beta`), so its request and response shape may change.
