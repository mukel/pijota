# Changelog

## v0.2.4

The terminal gets out of the way: it stops flickering, leaves the screen to the conversation, and
lets you select the prompt while the agent works. Menus get easier to read, `/skills` becomes a
picker, and pijota runs properly on a dumb terminal and under a C locale.

### Features

- **`/skills` is a picker.** Each row is a skill's name and the first sentence of its
  description; the selected skill's whole description and file show under the list, and Enter
  puts `/skill:<name>` on the prompt, to run as it is or with instructions typed after it.
  Typing `/skill:` completes the names.
- **`/model` shows model names** (GLM 5.3 Flash rather than
  `accounts/fireworks/models/glm-5p3-flash`), with the provider on each row; search still matches
  the id. `←`/`→` in the picker set the thinking level, so model and effort are chosen in one
  place.
- **Menus are easier to read.** Names are drawn in the normal weight and only their details dim,
  where a whole list used to be one grey block. Every hint bar draws its keys in the accent and
  what they do dim, and every menu footer lists its hints in the same order.
- **A pj mark in the startup banner**, after the pijota.org logo: pixel letters with a drop
  shadow, drawn in the theme's own colours (a gradient from the wordmark's root colour to its
  accent). Terminals under 60 columns, quiet startup and colourless themes keep the one-line
  wordmark.

### Fixes

- **No more flicker.** Redraws that print nothing new rewrite only the rows that changed, so a
  spinner tick touches the status bar and nothing else. The refresh rates return to their
  pre-0.2.3 values: the spinner at 8 frames a second, the streaming preview at 30.
- **The prompt stays selectable while the agent works.** Terminals drop a selection when the
  cells under it are rewritten, even with the same text; the prompt's rows are no longer
  rewritten unless they change.
- **The prompt sits inline again**, right under the conversation, instead of pinned to the
  bottom of a screen it filled with blank rows.
- **`TERM=dumb` works.** pijota used to get no terminal size there, so every row folded at 20
  columns, and no raw mode, so keys echoed over the status line until Enter. It now gets the
  real terminal, without colour. `NO_COLOR` set to an empty string no longer turns colour off
  (no-color.org), and switching theme no longer brings colour back where it was refused.
- **UTF-8 under a C or unset locale.** Java took such a terminal for ASCII, so the JVM build and
  the jar printed every non-ASCII character as `?` (the frame, `❯`, `·`) and read typed input the
  same way. The native binary was not affected.
- **The start screen's recent sessions** have a dim title, and on a narrow terminal they give up
  their token counts before a session name is cut.
- **A panel line that fits stays on one row**, where an indented line in `/skills` or
  `/context` used to wrap its last word onto a row of its own.
- **The javadoc jar ships no web fonts**: `--no-fonts` is pinned in the release build so a
  changed plugin default cannot add the DejaVu fonts back.
- **Coloured command output costs the model plain text.** You still see the colours; the model's
  copy drops the escape codes, which could triple the tokens of a colourful `bash` result.
- **A long tool output is cut at line ends**, so the cut no longer splits an escape code and
  leaves stray `48;2;…m` text on screen.

## v0.2.3

144 commits since v0.2.2: 93 fixes, 20 features. The themes: every provider is current and is
sent the thinking level you chose, a stream that is cut off is an error rather than a short
answer, compaction never deletes what its summary did not cover, the web, Telegram and editor
frontends catch up with the terminal, and the web UI and terminal both get a quieter look.

### Features

- **The model catalog is current.** Rebuilt from models.dev for every provider: GPT-6.x, Claude
  Opus 5.5 / Fable 5.2 / Sonnet 5.5 / Haiku 5.5, Gemini 4 (Carbon is Google's default), Grok
  4.7, Kimi K3.1, DeepSeek V4.1 Flash, GLM 5.3/5.4 (5.4 on Baseten too), MiniMax M3, Qwen4 and
  more (74 models), with long-context price tiers. Retired and deprecated ids are gone, and
  provider defaults point at live models.
- **A new web UI**: one ink colour on white or near-black, a centred landing page, your turns
  as soft pills, answers as plain text set larger for reading, tool calls and thinking as quiet
  rows that open into a card, and a single rounded composer. Still fully offline.
- **A calmer, anchored terminal**: bottom-anchored editor and two-line split footer (workspace on
  row 1, usage left and model · thinking right on row 2), clean empty prompt, two-line launch
  strip with an active context cue (`AGENTS.md` and loaded skills), tinted user turns, active-row
  selection bars, hairline headers, railed dialogs/errors, and two new built-in themes
  (`catppuccin-mocha`, `tokyo-night`).
- **Faster perceived streaming and live tool feedback**: 60fps stream tail, live rolling output
  previews for running bash and parallel tools, zero-wakeup terminal writer, and pure-Java
  `.git/HEAD` branch resolution.
- **Shared `/think`, `/usage`, `/status` and `/name` across frontends**: available in web,
  Telegram, ACP, and TUI from one implementation.
- **MCP tools stay out of the context until needed**, as in pi: they are no longer declared up
  front, the system prompt names each server with its `description`, and the model loads the
  tools it needs with the new `tool_search`. A large MCP setup no longer costs its whole schema
  on every request. `"deferred": false` on a server, or `--no-mcp-defer`, declares tools
  directly.
- **`Ctrl+V` pastes an image** from the clipboard into the prompt.
- **Sessions title themselves** after the first turn (`--no-auto-title` turns it off).
- **Claude 4.6 and later get adaptive thinking**, with the level sent as an effort, thinking
  shown summarized, and a thinking block replayed into a changed history dropped instead of
  failing the request.
- **`cache_ttl: "1h"`** keeps Claude's prompt cache for an hour, so a reply after a pause does
  not pay for the whole conversation again. Opt-in.
- **`compaction.reserve_tokens` takes a share of the window**, such as `"10%"`.
- **The status bar shows what the session has spent.**
- **Every frontend reports every compaction**, automatic ones included, and editors (ACP) see
  retries and compactions instead of a stalled turn.
- **A stop before the answer takes the prompt back** on web and Telegram too.
- **`/copy` works over SSH**, through the terminal (OSC 52) when there is no local clipboard.
- **`--tools +name` adds a tool** to the defaults instead of replacing them.
- **Leaving says how to come back** (`pj --session <id>`), and a resumed session opens on a
  recap of where you were.
- **A tool with no label of its own shows what it was asked**, as `key=value` pairs.
- **langchain4j 1.24.0.**

### Fixes worth naming

- **The thinking level reaches every provider.** DeepSeek and Kimi Coding ignored it (checked
  against the live APIs); Gemini 3 and later are sent a level, not a budget; off asks Claude
  for nothing instead of a low effort.
- **A cut-off stream is an error, at once.** Codex, Anthropic and Gemini streams that end
  without a stop reason are retried, not taken for a finished answer, and the idle watchdog
  bounds silence, not length.
- **Thinking goes back signed** (#1), so tool-calling turns on Claude and Gemini are no longer
  rejected on replay.
- **Compaction never deletes what a summary did not cover**, retries its summary, can be
  stopped, and fails a turn honestly when the context is full.
- **Concurrent OAuth refreshes no longer log everyone out.**
- **A message typed mid-turn shows when it is sent**, after the answer it waited behind, and an
  extension's re-prompt is no longer handed to you as your own unsent text.
- **Tools search where asked, keep long output's end, and never delete a file patched in
  place**; edits that miss say what nearly matched.
- **Pastes, keypads and silent stdin**: a paste is text, all of it; the keypad types what it
  says; a silent stdin no longer hangs startup.
- **DeepSeek and Gemini get minutes to start and to pause**, so a long think is not cut off
  as a stalled stream.
- **A stalled stream is always retried.** When cancelling the abandoned stream failed, the
  turn waited forever with no retry and no error.
- **`pj -p` prints a retried answer whole**, on a line of its own, instead of splicing it onto
  what the failed attempt had printed.
- **Web search uses the key you set** (Exa, Parallel) and falls through to the next backend
  when one fails.
- **The terminal reads better**: a wrapped list item stays under its text, a wrapped quote
  keeps its bar, an answer starts a row below its prompt, and "press again" hints last as long
  as a second press counts.
- **`--model`, `--provider` and `--thinking` win over a resumed session's own**, instead of
  being silently replaced by them.
- **`pj -p "…"` spawned from Node or Bun no longer hangs on macOS** either: a silent socket on
  stdin is recognised there too.
- **Editors (ACP) can pick every thinking level**, xhigh and max included.
- **`--whoami` works from every frontend**, and is no longer reported as an unknown flag.
- **`rm -f x && git log -r` is no longer blocked** as a recursive delete.
- **`--mode json` keeps its `assistant` and `result` lines in the native binary**, which
  dropped them in silence.
- **A switch leaves the prompt alone**: `pj --todo fix the bug` filed "fix" as the flag's value.
  An extension flag takes a value only as `--flag=value`, as documented.
- **`pj -p "/usage"` says where commands run** instead of sending it to the model, which made
  one up; a prompt template still expands.
- **Every frontend says what to do about a bad key, credit or network**, not only the
  terminal, and a mistake on the command line is no longer reported as a crash.
- **`/prompts` answers when there are no templates**, and says where they go.
- **`-s <path>` uses the path named**, a new one included, and a session or `-e` extension
  that fails to load says so on screen instead of only in the log.
- **The terminal reads better still**: pickers use a third of the screen instead of five rows,
  Ctrl+C on a draft clears it without arming the exit, a command is listed once, the live
  thinking line keeps its rail, a wrapped command stays within the width, a disabled extension's
  command says how to enable it, and `--help` keeps each description under its flag at any width.
- **The web `/` menu floats above the composer and scrolls**, so a short or landscape phone
  keeps both on screen, and a screen reader can follow it. A table wraps its cells instead of
  running thousands of pixels wide.
- **The `question` tool works in the web UI**, and in the terminal a list of questions is
  labelled by its first, the answer shows on the result line, and Esc dismisses a waiting
  question without stopping the turn.
- **`--export out.html` writes HTML**, an RPC request without a prompt is answered rather than
  rejected as unparseable, and a missing session is named in every not-found answer.
- **The `/tree` picker offers places to go back to**, not the tool steps between them, numbered
  as the tree numbers turns.
- **A table too wide for the terminal shows its rows as records** instead of splitting words, a
  multi-line command reads as written, and `/context` previews only the newest summary.
- **An MCP server that dies during its handshake is reported at once**, not after a 15-second
  wait for a reply that could never come.
- **Resizing the terminal no longer litters scrollback.** Each resize step pushed the whole
  screen, a stale prompt and a screenful of blank rows into history; the prompt is now redrawn
  in place, counted against how the terminal re-wrapped it. Under tmux a resize still starts
  the screen over, once per pause rather than per step, and without the blank rows.
- **MCP tools reach `pj -p`, `--mode rpc` and sub-agents**, which never loaded them, and a run
  stopped by `--max-turns` says so and exits 1 instead of ending in silence.
- **Every process a tool starts is in its own process group**, so stopping a command, a job or
  pijota itself stops everything it started, not just the shell.
- **Every option takes `--name=value` as well as `--name value`**, and an unknown option is a
  usage error (exit 2). `--thinking=low` was filed as an unknown flag, warned about and ignored,
  and the run went on at the default level with exit 0; a typo such as `--readonyl` now stops
  the run instead of starting one with full write access. A value given to an option that takes
  none (`--no-session=1`) is an error too.
- **`pj @shot.png "what is this?"` sends the image.** `@file` on the command line inlined text
  only, so an image or PDF reached the model as a read error. It now attaches media as the
  terminal does (images, PDFs, audio and video, with quoted paths and globs), inlines text, and
  refuses a missing file, a directory or unreadable bytes before any turn is paid for. `@file`
  with no prompt is refused rather than silently dropped, and a directory is no longer listed.
- **Thinking starts at medium when nothing sets it**, as in pi and as the settings docs always
  said. An unset level fell through to off, so a fresh install never thought at all.
- **A message typed mid-turn steers it**, as in pi: Enter during a turn is taken at the next
  step, after the tool calls in flight, and `Alt+Enter` queues a follow-up for when the model
  stops. The queue shows which is which (`Steering: …`, `Follow-up: …`). Only follow-ups existed,
  so a model that kept calling tools never took a question typed meanwhile, and a `jobs_output`
  wait now ends as soon as one is typed. The web UI, Telegram and editors (ACP) steer the same way;
  an editor's second prompt mid-turn used to start a second agent loop on the same history,
  and the first prompt was never answered.
- **Exiting leaves the terminal as it was.** A double Ctrl+C could end the process before the
  terminal was restored, and a Ctrl+Z / `fg` left the shell in the Kitty keyboard protocol, so
  Ctrl+C and other shortcuts stopped working in the shell afterwards.
- **Windows can start the terminal UI** (it had no console provider), `$SHELL` is used only when
  it is a POSIX shell that exists (fish, nushell, Git Bash's MSYS path), and Windows paths work
  with `@file`.
- **A bad Anthropic key says how to fix it.** Anthropic's `invalid x-api-key` was not recognised
  as an auth error, so it printed the provider's words and no `pj login anthropic` hint.
- **A numbered answer to a question is sent as the option it names**: typing `2` for "2) apple"
  sends "apple", as the web UI and Telegram already did, instead of a digit the model had to map
  back to its own list.
- **The web UI shows the end of every reply.** The settled reply was told apart by carrying
  token usage, so with an OpenAI-compatible server that reports none, the last words of a reply
  could stay missing in the browser.
- **`/transcend` works with `PIJOTA_HOME` set.** A test read the real environment, so every
  rebuild by someone who sets it failed its own test run.
- **For extension authors: two hooks that never fired are gone.** `onBashToolCall` was
  registered but never called, so an extension using it to block a command silently did not;
  use `onToolCall`, which sees every bash call. `registerThinkingHeaderText` collected text that
  nothing displayed. An extension calling either no longer compiles, where before it did nothing.
- **The tests pass on macOS** (#2).

## v0.2.2

7 commits since v0.2.1: 4 fixes, 3 features. A small release with one theme: the messages
the agent sends now survive order-validating providers, and compaction no longer persists a
checkpoint it cannot stand behind.

### Features

- **The browser picks its own headless mode.** When no display is available the browser
  session goes headless on its own instead of failing to launch.
- **Extensions can declare auxiliary boolean flags.** An extension's `--flag` no longer needs
  a value; it is a switch.
- **GLM 5.3 and 5.3 Flash joined the catalog** on Fireworks, both with a 1M context window;
  Flash is multimodal at a tenth of the price.

### Fixes worth naming

- **A dangling `tool_choice` no longer breaks tool-less requests.** Summarization and other
  side requests sent a leftover `tool_choice` that strict validators reject.
- **Compaction refuses a length-stopped summary** instead of persisting a truncated one as
  the session checkpoint; the finish reason is plumbed through `StreamResult`.
- **Injected messages wait for an append-safe point.** A custom message arriving mid-turn or
  mid-compaction used to land between a tool call and its result, which order-validating
  providers reject on replay; it now queues and flushes after tool results, at turn end, at
  compaction end, or when the agent settles.
- **Overlapping history rewrites are refused.** `/compact` and `/undo` can no longer rewrite
  the same history at the same time.
- **Job completion notices are delivered, not queued** behind whatever the agent is doing,
  and the web composer's multiline layout no longer wastes its rows.

## v0.2.1

125 commits since v0.2.0: 50 fixes, 10 features. The theme of the release is that the
session leaves the terminal: your live conversation can be driven from a phone or a browser,
and the numbers the agent works with -- context windows, retries, limits -- are the real ones
now, not the ones the catalog guessed.

### Features

- **`/remote-control`** puts the live session behind a channel of your choosing instead of
  starting a new one: a Tailscale URL for your devices only (foreground `tailscale serve`
  child, dies with pijota), a `cloudflared` quick tunnel for a public `trycloudflare.com`
  URL, the Telegram bot, or a LAN web bind. The web and Telegram channels share one startup
  path, and each tunnel carries its own bind host, banner and diagnostics.
- **The catalog tells the truth about context.** Pijota reads the context length a provider
  reports, resolves a local server's window live instead of from a stale cache, and a bare
  `--provider` means that provider's default model. GPT-5.6 Sol, Terra and Luna and Kimi K3
  256K joined the catalog, and a one-million-token window is spelled `1M` in the status bar
  too.
- **Compaction at an absolute token ceiling.** Compaction now fires against a ceiling you can
  set, not only just under the context limit, and it stops retrying an overflow that
  compaction cannot fix. The context anchor invalidates itself when the history it measured
  is gone, so `/undo` and `/compact` can no longer leave a stale measurement behind.
- **Retries are visible.** When a request is retried, the agent says so instead of silently
  waiting out the backoff.
- **`editor` and `proxy` settings**, explicit before ambient: the `editor` key names the
  command `Ctrl+G` opens, and `proxy` sits between `-Dpijota.proxy` / `PIJOTA_PROXY` and
  `HTTPS_PROXY` in precedence.
- **Usage errors, a help that fits, a resize that repaints.** Bad flags fail with the flag
  named, `--help` fits an 80-column terminal, and narrowing the window repaints the rules
  instead of threading blank rows through the transcript.
- **Security verdicts are logged.** Every decision on a dangerous command goes to the log,
  and `/export` redacts credentials on the way out.

### Fixes worth naming

- **One bad byte no longer costs a whole conversation.** A corrupt session entry is skipped
  instead of failing the open, and session writes fsync what nobody can reproduce.
- **Every user message is persisted, not only the typed one.** A piped prompt used to reach
  the agent loop without ever being written to disk, so a resumed session had the model
  talking to itself.
- **Esc stops the turn, not the program.** The Ctrl+C hint that read as the way to stop what
  is running is gone -- and **Ctrl+Z stops the supervisor too**, not just the worker it
  started. A supervised worker can no longer outlive the supervisor that spawned it.
- **Sub-agents got an absolute classpath**, so a `task` spawned from a relative launch no
  longer fails to find its own tools.
- **The status bar stopped twitching** as the token count filled, and a dead terminal leaves
  quietly instead of letting Shift+Tab rewrite `settings.json` on the way out.
- **The web UI streams events over POST**, so a buffering tunnel can no longer stall the
  chat, and the 128KB flush pad that papered over it is gone.
- **A goal loop stopped queueing the same re-prompt two dozen times**, and `--export` takes
  a session id and names the session it exported.

### Polish

The TUI was decomposed into named pieces -- keys as data, one class for "what is running
right now", the input loop reading as a loop, every agent event answered in one line -- and
the confirm keys live on the question, not in the warning slot. Two perf passes: pijota
stopped resolving a provider's name on every launch, and the web SSE buffer is scanned once
instead of once per chunk.

### Removed

- **Plan mode is now an example extension**, off unless asked (`--plan`). It stopped
  throwing away the prompt cache on entry and gives back the tools it borrowed on exit, but
  it is a pattern to copy, not a feature to ship.

## v0.2.0

159 commits since v0.1.0: 69 fixes, 28 polish passes, 19 features. The theme of
the release is that the terminal now tells the truth -- about what it drew, what
it is doing, and what it can do.

### Features

- **Next-message suggestion** (`--suggest`, off by default). After a turn, the
  message you are most likely to type next appears as ghost text; Tab accepts it,
  Enter never does. It reuses the turn's cached prefix, so it costs a fraction of
  a fresh request, and it is answered by the session's own model -- though never
  at the session's reasoning effort, since thinking is the entire delay before a
  suggestion appears and none of it improves a five-word sentence. In the TUI and
  in the web UI, where a tap accepts it instead.
- **`--mode json` streams events** as NDJSON while the run happens, instead of one
  blob at the end, so a wrapper can follow along.
- **`pijota auth`** prints a credential for another tool to borrow.
- **Kitty keyboard protocol**, so modifiers stop being guesswork, and Ctrl+Alt is
  a keyspace extensions can bind into.
- **`/jobs`, `/kill`, `/bg`** and Ctrl+B backgrounding for long-running commands.
- **`--license`** prints pijota's license and the attribution notices for everything embedded in the
  binary. The binary is what most people have, and the repository is not part of it.

### Fixes worth naming

- **A resize damaged the transcript.** Any row that filled the last column was
  flagged wrapped by the terminal, so narrowing the window by a single column
  split the prompt rules, shifted everything below them, and left a doubled rule
  and blank rows threaded through output already on screen -- permanently, since
  new output appends below. Rules now stop one column short. (Print 100 `─` in a
  100-column tmux pane and resize to 99: it comes back as 99 + 1. Print 99 and it
  survives.)
- **The prompt lied about what Enter would do.** With the completion popup open,
  arrowing to `/model` left the ghost reading `/help`: the popup and the prompt
  are two views of one pending choice and nothing kept them in step.
- **Narrow terminals collapsed the pickers.** At 60 columns `/model` sized its
  title column to the longest id and rendered every row as `[deepseek]  …`, and
  the selector footer was clipped mid-word, losing "Esc cancel" -- the one hint
  that says how to get out. Everything that has to shrink now gives way in
  priority order and never cuts through a value.
- **`--mode rpc` was unreachable.** JSON-RPC arrives on stdin by definition, and
  the branch that claims redirected stdin ran first, so the request lines were
  concatenated into a prompt and answered by the model in prose. The mode was
  reachable only from a terminal, where nothing can speak to it.
- **`--api-key` did nothing.** It was parsed, resolved, and dropped; runs used the
  stored credential instead, or failed as "apiKey cannot be null or blank" while
  holding the key they had been handed. `--fork` and `--verbose` were dead the
  same way.
- **`pijota -p` sessions had no question in them.** Print mode prompted the agent
  loop directly, past the one place a user turn is written to disk, so
  `--continue`, `--fork`, `/load` and `--export` all resumed a conversation where
  the model appeared to be talking to itself.
- **Terminal widths were wrong for every mark pijota draws.** The tool glyphs,
  the user marker, the interrupt mark and the caret were all measured two cells
  wide and drawn in one, so headers wrapped early and columns drifted. Emoji were
  wrong in the other direction: a variation selector counted as a column, and a
  joined emoji as the sum of its parts.
- **`!zsh` hung the frontend indefinitely.** A captured subprocess was given a
  pipe for stdin that nobody wrote to and nobody closed, so anything reading
  stdin blocked forever. That applied to every captured child, including the
  model's own bash calls.
- **`--browse` extracted nothing in the native binary.** The injected scripts
  were loaded from the classpath and never registered for the native image, and
  the loader answers "" for a missing resource.
- **Every extension keybinding was dead.** Both shipped shortcuts bound Ctrl+Alt,
  which no decoder path could produce, while `/help` listed them.
- **An unreachable host looked like a hang.** Three HTTP clients set no connect
  timeout, so the OS decided; `/refresh` and `login` could sit for minutes.

### Polish

The interface now speaks one language. Blocks open with a mark that means
something and close when they end; red means something failed, amber means not
right now, and an empty list is neither; a model is named `provider/model` with
its real id everywhere, so it can be pasted back into `--model`; panels share one
header grammar; only one overlay is open at a time; and the effort chip names
every level, including off.

`--help` fits an 80-column terminal, its columns line up, and every flag it
advertises does something.

### Removed

- The four Catppuccin themes, which were vendored incompletely: all of them left
  the main text slot unset, so the palette coloured everything except the thing
  you read. `dark`, `light`, `gruvbox-dark` and `gruvbox-light` remain.

## v0.1.0

First release.

Pijota is a coding agent written in Java, shipped as a single native binary. It reads and edits code,
runs commands, searches files, browses the web, uses MCP tools, delegates to sub-agents, and remembers
work across sessions.

### Highlights

- **Single native binary.** GraalVM native-image; ~10ms startup, ~25MB resident.
- **Any model.** OpenAI, Anthropic, Gemini, OpenAI-compatible endpoints, local servers, custom
  providers, aliases, OAuth and API keys. All three provider wire formats are smoke-tested against the
  native binary (`make native-smoke`).
- **Append-only TUI.** No alternate-screen takeover: output stays in normal scrollback, so copy,
  search, scroll and panes keep working. Streaming markdown, diffs, fuzzy pickers, themes, `$EDITOR`
  integration.
- **Real tools.** read, write, edit, apply_patch, glob, grep, ls, bash, webfetch, websearch, question,
  task (parallel sub-agents in separate processes, optionally in isolated git worktrees).
- **Durable sessions.** Append-only JSONL entry tree: resume, fork, branch, compact, name, import,
  export. A crash mid-turn is repaired on the next open rather than corrupting the file.
- **Five frontends** on one agent core: TUI, print mode, JSON-RPC, ACP (Zed and other editors), a
  local web UI with phone pairing, and a Telegram bot.
- **Extensions and MCP.** Add tools, slash commands, keybindings, prompt context, status lines and
  safety hooks; import tools from MCP servers.
- **Self-modification** (`--transcendence`, off by default): edit its own source, build, test, respawn,
  and recover from a failed self-update.

### Requirements

JDK 21 for the JBang install path; the native binary needs no JDK. Linux and macOS are first-class;
on Windows use WSL.

### Install

```bash
jbang app install --name pj org.pijota:pijota:RELEASE          # JVM
jbang app install --native --name pj org.pijota:pijota:RELEASE  # native image
```

### Known limitations

- Not a sandbox: pijota runs with your user's permissions. Use a container, VM or disposable worktree
  when you need hard isolation.
- Compaction triggers near the context limit; there is no manual compaction of a small conversation.
- Windows support is best-effort and expects Git Bash or a configured `shell_path`.
