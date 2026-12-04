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
      on_attach = function(client, bufnr) end,  -- optional, see below
    })
  end }
```

With Nix, the flake's `nvim-plugin` package is this directory, with its default `cmd`
pinned to the `horizon` from the same build. You can still override it with `setup({ cmd = ... })`:

```nix
# home-manager
programs.neovim.plugins = [{
  plugin = inputs.horizon.packages.${pkgs.system}.nvim-plugin;
  type = "lua";
  config = ''require("horizon").setup({ filetypes = { "scala", "java" } })'';
}];
```

Without home-manager, `nix build github:ghostbuster91/horizon#nvim-plugin` and put
`result` on your `runtimepath` (or give lazy.nvim `dir = "/path/to/result"`).

Log in once with `horizon login --url https://horizon.example.com`.

- `on_attach(client, bufnr)` runs for every buffer Horizon attaches to, `horizon://`
  buffers included. Give it the function your other servers get (nvim-metals'
  `on_attach`, say) and the buffer-local mappings you set there also work in a
  `horizon://` buffer, where no other server attaches to set them.
- The usual LSP mappings (`gd`, `gr`, `gi`, `K`, workspace symbols) work. In your own
  files, Horizon adds only answers that lie in other repositories. Inside a `horizon://`
  buffer, Horizon answers everything.
- The server starts for any buffer of `filetypes` inside a git checkout whose `origin`
  names a repository Horizon knows.
- `nvim horizon://owner/name@sha/path` works from any directory, without a checkout: when
  no server is running, opening a `horizon://` buffer starts one with no workspace. Neovim
  does not wait for it: the buffer opens empty and fills in once the server is up, a
  couple of seconds later. A line given with it (`nvim +42 horizon://...`) is lost, since
  the buffer has no lines yet. With a server running, the file is there at once.
- A `horizon://` buffer gets its language's filetype, for highlighting. If your language
  server attaches by filetype (nvim-metals, nvim-jdtls), have it skip buffers whose name
  starts with `horizon://`: there is no file behind them for it to read.
