# RequestNest

**A free REST and GraphQL client inside IntelliJ IDEA. No account, no cloud.**

[![CI](https://github.com/nasrij/requestnest/actions/workflows/ci.yml/badge.svg)](https://github.com/nasrij/requestnest/actions/workflows/ci.yml)
[![JetBrains Marketplace](https://img.shields.io/jetbrains/plugin/v/37773?label=Marketplace)](https://plugins.jetbrains.com/plugin/37773-requestnest--rest-api-client)
[![Release](https://img.shields.io/github/v/release/nasrij/requestnest)](https://github.com/nasrij/requestnest/releases/latest)

Send API requests, check the responses and keep them with your project, without leaving the IDE. You can bring your Postman
collections with you.

![Demo: paste a cURL command, send it, then run a whole collection](docs/images/demo.gif)

## Features

- **All common requests:** params, headers, auth, and JSON, XML, form, multipart, GraphQL or file bodies
- **Collections and environments** for one project, or shared by all your projects
- **Checks without code** for status, time, headers and JSON
- **Chained requests:** save a login token from one response and use it in the next request
- **Collection runner:** send a whole folder in order and see what passed
- **Secrets in the IDE password store**, not in a file
- **Import** from Postman (v2.0 and v2.1) and cURL
- **Export** to Postman, cURL, Java, Kotlin, Python and JavaScript

| Check responses | Run a collection |
|---|---|
| ![Three passed checks below a request](docs/images/check-responses.png) | ![Four requests sent in order, all passed](docs/images/run-a-collection.png) |

## Install

Works with IntelliJ IDEA 2025.3 or later, with or without an Ultimate subscription.

**From the IDE:** open **Settings > Plugins > Marketplace**, search for **RequestNest** and click **Install**. Or open the
[Marketplace page](https://plugins.jetbrains.com/plugin/37773-requestnest--rest-api-client).

**From a file:** download the zip from the [latest release](https://github.com/nasrij/requestnest/releases/latest). Then open
**Settings > Plugins**, click the gear icon and choose **Install Plugin from Disk…**

## First request

1. Open **RequestNest** in the left tool window bar.
2. Click **+**, then enter a URL or paste a cURL command.
3. Press **Ctrl+Enter** (**Cmd+Enter** on macOS).

Coming from Postman? Export your collection as v2.1, then click the import button in the RequestNest window.

## Questions and ideas

[Open an issue](https://github.com/nasrij/requestnest/issues) for a bug, a question or a feature you miss. For a bug, add your IDE
version and the steps that cause it. Leave out tokens and passwords.

## Tips

- **+** adds a request. In the URL field you can also paste a whole cURL command.
- **Ctrl+Enter** (Cmd+Enter on a Mac) sends the request.
- `{{name}}` inserts a variable. The active environment comes first, then the folder, then the collection.
- Built-in variables: `{{$guid}}`, `{{$timestamp}}`, `{{$isoTimestamp}}`, `{{$randomInt}}`, `{{$randomBoolean}}`, `{{$randomEmail}}`.
- **Checks** tab: test the response, and save parts of it in variables (for example `$.token`) for later requests.
- Right-click a folder to run all its requests, edit shared auth and variables, or export it for Postman.
- Requests in a collection save automatically. A request that is not in a collection has a **Save to Collection…** button.

## Where data is stored

| What | Where |
|---|---|
| Project collections and environments | `.requestnest/collections.json` in the project |
| History and selected environment | `.requestnest/local.json` in the project |
| Global collections and environments | `requestnest/workspace.json` in the IDE config folder |
| Values of variables marked **Secret** | the IDE password store |

- You choose **This project** or **Global** when you create or import a collection. To change it later, right-click the
  collection and choose **Make Global** or **Move to This Project**.
- The `.requestnest` folder is kept out of Git by its own `.gitignore`. To commit your collections, open the **⋮** menu of the
  RequestNest window and switch off **Keep .requestnest Folder out of Git**. History still stays out.
- Cookies are kept per project, until the project is closed.
- Tokens typed directly into a request are stored as plain text, so use a secret variable for those.

## Not included

Postman's JavaScript scripts are kept for export but not run. There is no OAuth 2 flow, WebSocket, gRPC, mock server
or cloud sync.

## Coming from Dispatch

RequestNest is the new name of Dispatch. Uninstall Dispatch, then install RequestNest. It copies your collections,
environments, history and secrets the first time you open it in a project. The old `.dispatch` folders stay; delete them
when everything is there.

## Build from source

Requires JDK 21.

    ./gradlew runIde        # try it in a separate IDE
    ./gradlew test          # unit tests
    ./gradlew buildPlugin   # writes build/distributions/*.zip

- `.github/workflows/`: tests for every change, and releases. See [RELEASING.md](RELEASING.md).
- `core/`: requests, variables, checks, import and export. No IDE code.
- `ide/`: tool window, editors, dialogs and storage.

## Licence

All rights reserved. The code is public to read, but it is not open source. See [LICENSE](LICENSE).

Postman is a trademark of its owner. RequestNest is independent and not affiliated with Postman.
