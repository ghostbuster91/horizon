# Horizon for Neovim

Runs `horizon lsp` next to your language server and opens the
`horizon://owner/name@sha/path` locations it returns. Those are files in other
repositories, at the exact commit Horizon indexed, and they open read-only.
Requires Neovim 0.10 or later.

```lua
-- lazy.nvim, from a checkout of this repository
{ dir = "/path/to/horizon/editors/nvim", config = function()
    require("horizon").setup({
      cmd = { "horizon", "lsp" },  -- add "--url", "https://..." if logged in to several
      filetypes = { "scala", "java" },
    })
  end }
```

Log in once with `horizon login --url https://horizon.example.com`.

- The usual LSP mappings (`gd`, `gr`, `gi`, `K`, workspace symbols) work. In your own
  files, Horizon adds only answers that lie in other repositories. Inside a `horizon://`
  buffer, Horizon answers everything.
- The server starts for any buffer of `filetypes` inside a git checkout whose `origin`
  names a repository Horizon knows.
- A `horizon://` buffer gets its language's filetype, for highlighting. If your language
  server attaches by filetype (nvim-metals, nvim-jdtls), have it skip buffers whose name
  starts with `horizon://`: there is no file behind them for it to read.
