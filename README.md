# RequestNest – REST API Client

An HTTP client inside IntelliJ-based IDEs, version 2025.3 or later.

## Install

1. Open **Settings > Plugins**, click the gear icon and choose **Install Plugin from Disk…**
2. Select the `requestnest` zip of a GitHub release and restart if the IDE asks.
3. Open **RequestNest** in the left tool window bar.

### Coming from Dispatch

RequestNest is the new name of Dispatch. Uninstall Dispatch, then install RequestNest. It copies your collections,
environments, history and secrets the first time you open it in a project. The old `.dispatch` folders stay; delete them
when everything is there.

## Use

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

## Build from source

Requires JDK 21.

    ./gradlew runIde        # try it in a separate IDE
    ./gradlew test          # unit tests
    ./gradlew buildPlugin   # writes build/distributions/*.zip

- `.github/workflows/`: tests for every change, and releases. See [RELEASING.md](RELEASING.md).
- `core/`: requests, variables, checks, import and export. No IDE code.
- `ide/`: tool window, editors, dialogs and storage.

## Not included

Postman's JavaScript scripts are kept for export but not run. There is no OAuth 2 flow, WebSocket, gRPC, mock server
or cloud sync.

## Licence

All rights reserved. The code is public to read, but it is not open source. See [LICENSE](LICENSE).
