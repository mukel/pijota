# Terminal setup

Pijota works out of the box in any terminal. This page is for the cases where a
key does nothing, or does the wrong thing.

## Why modifiers are unreliable

A traditional terminal sends keys as bytes, and that encoding has gaps:

- `Shift+Enter` and `Enter` are the same byte. A plain terminal cannot tell you
  which one was pressed.
- `Esc` and `Alt+key` both start with the same byte. Telling them apart means
  waiting a few milliseconds to see whether more bytes follow, and guessing if
  they don't. Over a slow SSH link that guess is sometimes wrong.
- `Ctrl+Shift+P` and `Ctrl+P` collapse together on many terminals.

Pijota asks the terminal to use the
[Kitty keyboard protocol](https://sw.kovidgoyal.net/kitty/keyboard-protocol/),
which reports the key and its modifiers explicitly, so none of that guessing is
needed. Terminals that don't support it ignore the request and are unaffected,
and pijota pops the mode back off on exit and whenever it hands the terminal to
another program.

To see whether your terminal took it: press `Shift+Enter`. If it inserts a
newline instead of submitting, the protocol is active.

## Terminals that support it

Kitty, Ghostty, WezTerm, foot, iTerm2, Alacritty (0.13+), and recent Windows
Terminal all support the protocol. So does tmux 3.4+, but only if you turn it
on:

```conf
# ~/.tmux.conf
set -g extended-keys on
set -as terminal-features 'xterm*:extkeys'
```

Without those lines tmux swallows the extended keys and pijota falls back to the
legacy encoding.

## Terminals that don't

Everything still works; you lose only the keys the legacy encoding cannot
express. `Shift+Enter` will submit rather than insert a newline, so use one of
these instead:

| Instead of    | Use                     |
| ------------- | ----------------------- |
| `Shift+Enter` | `Alt+Enter` or `Ctrl+J` |

Apple Terminal is the common case here: it has no support for the protocol and
no way to add it. Use iTerm2 or Ghostty on macOS if you want `Shift+Enter`.

## Alt+Backspace

`Alt+Backspace` deletes the word before the cursor, the same as `Ctrl+W`. Some
terminals send nothing at all for it. On Ghostty, add:

```conf
keybind = alt+backspace=text:\x1b\x7f
```

## Colors

Pijota starts in `gruvbox-dark`. `--theme auto` picks a light or dark theme from
the terminal's background instead, as reported in `COLORFGBG` (Konsole and urxvt
set it; SSH does not pass it on, so auto is dark there). Pin a theme with:

```bash
pijota --theme dark
```

`/theme` switches interactively; `/theme` with no argument lists the themes.

Themes use exact (24-bit) colours. Under tmux, a client whose terminal tmux does
not know to take them, typically one attached over SSH, gets every colour rounded
to the nearest of 256, and the palette looks off. Tell tmux the terminal takes
them:

```conf
# ~/.tmux.conf, on the machine running tmux
set -g default-terminal "tmux-256color"
set -as terminal-features ',*:RGB'
```

then detach and attach again. Forwarding `COLORTERM=truecolor` over SSH
(`SendEnv` / `AcceptEnv COLORTERM`) does the same.

## Copying over SSH

`/copy` uses the clipboard command (`pbcopy`, `wl-copy`, `xclip`, ...) on the
machine pijota runs on. Over SSH or mosh that is the remote machine's clipboard,
so pijota asks the terminal instead (OSC 52), which copies onto the clipboard of
the machine you sit at. Most terminals allow it; tmux passes it on only with:

```conf
set -g set-clipboard on
```

## Nothing renders correctly

If output is garbled rather than merely missing a key, the terminal is probably
reporting a size or capability that doesn't match reality. Check:

```bash
echo $TERM        # "dumb" works, without colour
tput colors       # 256 or more for the default themes
```

With no locale set, or `LANG=C`, Java takes the terminal for ASCII; pijota writes UTF-8 anyway,
so a terminal that cannot show it needs a UTF-8 locale, not a setting in pijota.

Running pijota over a serial console or in a CI log is supported, but it detects
the non-interactive case and switches to plain output; use `-p` explicitly for
scripts.
