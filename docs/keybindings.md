# Keybindings

`/hotkeys` prints this inside pijota.

## Editing

| Key | Does |
|---|---|
| `Enter` | send; while a turn runs, steer it (taken after the tool calls in flight) |
| `Alt+Enter` | while a turn runs, queue a follow-up (sent once the model stops); otherwise a newline |
| `Ctrl+J` | newline |
| `Tab` | complete; on an empty prompt, accept a `--suggest` offer |
| `Ctrl+K` | delete to end of line |
| `Ctrl+U` | clear the line |
| `Ctrl+W` | delete the word before the cursor |
| `Ctrl+A` / `Ctrl+E` | start / end of line |
| `Ctrl+_` | undo |
| `Alt+_` | redo |
| `Ctrl+Y` | yank the last kill |
| `Alt+Y` | yank-pop |
| `Ctrl+G` | open the draft in `$EDITOR` |
| `Ctrl+V` | paste an image from the clipboard |
| `→` / `End` | at the end of the line, accept the ghost suggestion |

## Navigating

| Key | Does |
|---|---|
| `Up` / `Down` | history, or move within a list |
| `Ctrl+R` | reverse history search |
| `@` | fzf file completion, inserted as an `@ref` |
| `Ctrl+T` | fzf path completion, inserted raw |
| `Ctrl+P` | command palette |
| `Ctrl+L` | model picker |
| `Ctrl+Shift+P` | next enabled model |
| `Shift+Tab` | cycle thinking level |
| `Ctrl+O` | expand or collapse the status bar |

## Running

| Key | Does |
|---|---|
| `Esc` | interrupt; press twice to force |
| `Ctrl+C` | clear the line; twice in quick succession exits |
| `Ctrl+B` twice | send the running command to the background (needs the `jobs` extension) |

`/bg` does the same as Ctrl+B twice, for use inside tmux, where Ctrl+B is tmux's prefix.
In the session picker, `Enter` loads and `Ctrl+X` deletes. Ctrl+D stays quit: it is the EOF byte, so a closed stdin would otherwise delete a session instead of leaving.

## Remapping

`~/.pijota/keybindings.json` maps an action to a key or a list of keys. A malformed file is
ignored.

```json
{
  "app.command.palette": "ctrl+t",
  "app.model.select": ["ctrl+l", "ctrl+t"]
}
```

| Action | Default |
|---|---|
| `app.command.palette` | `ctrl+p` |
| `app.model.select` | `ctrl+l` |
| `app.model.cycleBackward` | `ctrl+shift+p` |
| `app.thinking.cycle` | `shift+tab` |
| `app.editor.external` | `ctrl+g` |
| `app.file.pick` | `ctrl+t` |
| `app.tools.expand` | `ctrl+o` |
| `app.clipboard.pasteImage` | `ctrl+v` |

Editor and selector actions remap the same way: `tui.input.submit`, `tui.input.newLine`,
`tui.input.tab`, `tui.editor.cursorUp` / `cursorDown` / `cursorLeft` / `cursorRight` /
`cursorWordLeft` / `cursorWordRight` / `cursorLineStart` / `cursorLineEnd`,
`tui.editor.deleteCharBackward` / `deleteCharForward` / `deleteWordBackward` /
`deleteWordForward` / `deleteToLineStart` / `deleteToLineEnd`, `tui.editor.undo`,
`tui.editor.yank`, `tui.editor.yankPop`, `tui.select.up` / `down` / `pageUp` / `pageDown` /
`confirm` / `cancel`.

Not every `ctrl+` key can be bound: `ctrl+m` is Enter, `ctrl+h` is backspace, and `ctrl+c`, `ctrl+d` and
`ctrl+z` are how a terminal interrupts, ends input and suspends. A name pijota cannot bind is
reported on startup and the action keeps its default, rather than being dropped in silence.

Key names: `ctrl+g`, `ctrl+l`, `ctrl+o`, `ctrl+p`, `ctrl+t`, `ctrl+v`, `ctrl+shift+p`, `shift+tab`,
`alt+up`, `alt+enter`, `up`, `down`, `left`, `right`, `home`, `end`, `pageup`, `pagedown`,
`enter`, `tab`, `backspace`.

Labels are shown in the platform's notation. Extensions register their own bindings; `/help`
lists them.
