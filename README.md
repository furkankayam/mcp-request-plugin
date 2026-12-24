<div align="center">

<img src="src/main/resources/META-INF/pluginIcon.svg" width="96" alt="MCP Request icon">

# MCP Request

**Connect to any MCP server from IntelliJ IDEA, run its tools by hand, and see exactly what goes over the wire.**

![IntelliJ IDEA 2025.2+](https://img.shields.io/badge/IntelliJ%20IDEA-2025.2%2B-3574F0)
![MCP 2026-07-28 and legacy](https://img.shields.io/badge/MCP-2026--07--28%20%2B%20legacy-6B57FF)
![Kotlin 2.2](https://img.shields.io/badge/Kotlin-2.2-7F52FF)
![Version 0.1.0](https://img.shields.io/badge/version-0.1.0-2E7D32)
[![License: Apache 2.0](https://img.shields.io/badge/license-Apache%202.0-D22128)](LICENSE)

[About](#about) · [Tour](#tour) · [Features](#features) · [Install](#install) · [Quick start](#quick-start) · [Development](#development)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/overview-dark.png">
  <img src="docs/images/overview-light.png" width="900" alt="The MCP Request tool window: a tool list, a generated argument form and the JSON response">
</picture>

</div>

## About

[Model Context Protocol](https://modelcontextprotocol.io) (MCP) servers give AI models tools to call, resources to read
and prompts to reuse. While you build one, though, the model is a poor debugger: it decides on its own which tool to
call, hides the raw messages, and rarely tells you why a call failed.

**MCP Request puts you in the model's seat.** Enter a server's URL or start command, and the plugin connects, lists
everything the server offers, and lets you call it yourself. You choose the arguments, you see the full response, and
you can inspect every JSON-RPC message in between. It all happens inside the IDE, right next to the server code you are working on.

It is useful when you want to:

- **Build a server**: change the code, reconnect, and call the tool again without leaving the editor.
- **Debug a server**: find out whether the problem is the schema, the arguments, the authorization or the transport.
- **Evaluate a server**: see what a third-party server really exposes before you hand it to an AI assistant.
- **Check compatibility**: test the same server with the stateless protocol and with the older, session-based one.

## Tour

### Fill in a form or write the JSON

The plugin turns each tool's schema into a form, with required fields marked and enums shown as lists. The form and the
JSON message stay in sync, so you can start in one and finish in the other.

### Watch the whole conversation

The **Console** records every request, response and notification with a timestamp. Select an entry to see its full JSON.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/console-dark.png">
  <img src="docs/images/console-light.png" width="900" alt="The JSON message editor above the console, which lists every message sent and received">
</picture>

### Sign in to protected servers

Pick Bearer, Basic, API key or OAuth 2.1. For OAuth, the plugin discovers the authorization server, registers itself
when the server allows it, opens your browser, and refreshes the token when it expires.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/authorization-dark.png">
  <img src="docs/images/authorization-light.png" width="900" alt="The Authorization tab with OAuth 2.1 selected">
</picture>

### Switch environments

Write `{{baseUrl}}` or `{{token}}` anywhere in a request: in the URL, command, headers, authorization, form fields or
JSON. Then choose **Development**, **Staging** or **Production** next to the connection status, and the same request uses
that environment's values. **Globals** apply everywhere, and the selected environment overrides them.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/environments-dark.png">
  <img src="docs/images/environments-light.png" width="700" alt="The environments editor with Globals, Development, Production and Staging">
</picture>

If the URL, headers or authorization use variables, changing the environment disconnects the request, so a call meant for
one server never goes to another.

### Organize requests in folders

Saved requests live in their own **MCP Saved Requests** tool window. Folders can contain other folders; rename, move or
delete them from the toolbar or the context menu, and double-click a request to open it.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/folders-dark.png">
  <img src="docs/images/folders-light.png" width="420" alt="Saved requests in nested folders">
</picture>

### Light, dark, and any size

The panel uses the IDE's own colors, so it follows your theme, and it rearranges itself to fit the tool window.

| Light | Dark |
| --- | --- |
| <img src="docs/images/overview-light.png" alt="The panel in the light theme"> | <img src="docs/images/overview-dark.png" alt="The panel in the dark theme"> |

**On the right**, where it opens by default, everything stacks into one column:

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/narrow-dark.png">
  <img src="docs/images/narrow-light.png" width="360" alt="The panel as a narrow column with the tools, arguments and response stacked">
</picture>

**Moved to the bottom**, the response sits next to the request:

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/strip-dark.png">
  <img src="docs/images/strip-light.png" width="900" alt="The panel as a wide, low strip with the response on the right">
</picture>

<sub>The pictures show the plugin's real panel connected to a small demo server. On GitHub, most of them follow your light or dark setting.</sub>

## Features

| Area | What you get |
| --- | --- |
| **Transports** | Streamable HTTP and STDIO |
| **Protocol versions** | `2026-07-28` (stateless) and the legacy versions from `2024-11-05` to `2025-11-25`, detected automatically or fixed in Settings |
| **Server features** | Tools, resources, resource templates, resource subscriptions and prompts, all searchable |
| **Client features** | Elicitation (forms and links), sampling with a reply you write, and roots |
| **Responses** | Formatted content with image previews, or the raw JSON, plus status, time and size |
| **Notifications** | Progress, log messages and list changes as they arrive; lists reload by themselves |
| **Authorization** | Bearer token, Basic, API key (header or query) and OAuth 2.1 with PKCE |
| **Appearance** | Follows the IDE's light and dark themes and adapts to wide, narrow and low tool windows |
| **Environments** | Named sets of `{{variables}}` plus globals, usable in text, number and JSON fields |
| **Saved requests** | Nested folders, and import of `mcpServers` JSON |

### How the protocol is chosen

```mermaid
flowchart LR
    A[Load Capabilities] --> B{Does the server answer<br/>server/discover?}
    B -- yes --> C[Stateless<br/>2026-07-28]
    B -- no --> D[initialize handshake<br/>2025-11-25 or earlier]
    C --> E[List tools, resources<br/>and prompts]
    D --> E
    E --> F[Run]
```

### Not included yet

OAuth step-by-step debugger, MCP Events, Skills, MCP Apps previews, scripts and tests, sharing saved requests with a team, and
drag and drop in the folder tree.

## Install

Build the plugin, then install it from disk:

1. Run `./gradlew buildPlugin` (on Windows, `.\gradlew.bat buildPlugin`).
2. In the IDE, open **Settings > Plugins > ⚙ > Install Plugin from Disk…**
3. Choose `build/distributions/mcp-request-0.1.0.zip`.

The plugin installs on IntelliJ IDEA 2025.2 and later. Automated compatibility checks have been run against 2025.3.

## Quick start

1. Open the **MCP Request** tool window on the right side of the IDE.
2. Choose **HTTP** and enter a URL, or choose **STDIO** and enter a command. This one starts the official test server
   and needs Node.js:

   ```
   npx -y @modelcontextprotocol/server-everything
   ```

3. Click **Load Capabilities**.
4. Select a tool, resource or prompt and fill in its arguments.
5. Click **Run**.
6. Click **Save Request** in the tool window's title bar to keep it, in a folder if you like.

Already have a configuration for another MCP client? Click **Import JSON Configuration** in the tool window's title bar
and paste it:

```json
{
  "mcpServers": {
    "everything": {
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-everything"]
    }
  }
}
```

## Security and privacy

- Headers, environment variables, authorization details and the values of `{{variables}}` are kept in the IDE's password store.
- The URL, command and message of a saved request are stored as plain text. Use a `{{variable}}` for secrets there.
- The Console shows messages in full, including any secrets in them. It is cleared when the tab closes.
- SSL certificates are verified by default. You can turn this off per request in **Settings**.
- STDIO servers run on your computer with your permissions, so only start commands you trust.

## Development

You need JDK 21.

| Command | What it does |
| --- | --- |
| `./gradlew runIde` | Starts a separate IDE with the plugin installed |
| `./gradlew test` | Runs the tests |
| `./gradlew buildPlugin` | Creates the installable ZIP |
| `./gradlew verifyPlugin` | Checks compatibility; downloads several IDEs unless you pass `-PverifyIde=<IDE folder>` |
| `./gradlew test --tests '*ScreenshotTest' -Pscreenshots` | Redraws the pictures in this file |

```
src/main/kotlin/io/github/furkankayam/mcprequest
├── core    MCP client: transports, protocol negotiation, OAuth. Does not depend on the IDE.
├── store   Saved requests, folders, environments and the password store
└── ui      Tool window, forms and dialogs
```

## License

Copyright 2026 furkankayam. Licensed under the [Apache License 2.0](LICENSE).

---

<sub>MCP Request is an independent project and is not affiliated with JetBrains or the Model Context Protocol project.</sub>
