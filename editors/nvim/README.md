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
      filetypes = { "scala", "java", "go" },
      on_attach = function(client, bufnr) end,  -- optional, see below
      mappings = { parent = "-", open = "<CR>", reveal = "_" },  -- optional, see below
      tree = { split = "left", width = 40, icons = true },  -- optional, see below
      progress = true,  -- optional, see below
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
  config = ''require("horizon").setup({ filetypes = { "scala", "java", "go" } })'';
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
  does not wait for it: the buffer opens empty and fills in once the server is up, about
  a second later with the Nix build (twice that without it). A line given with it (`nvim +42 horizon://...`) is lost, since
  the buffer has no lines yet. With a server running, the file is there at once.
- A URI ending in a slash is a directory of that commit, opened as a tree:
  `horizon://owner/name@sha/src/main/`, and `horizon://owner/name@sha/` for the
  repository's root. `<CR>` on a file opens it; on a directory it expands it in place
  (`▸` becomes `▾`), and collapses it again. In a `horizon://` file, `-` opens the
  directory it is in, with the cursor on the file. In a directory, `-` opens its parent
  with that directory expanded as it was, so going up from a file shows more and more of
  the repository around it. `_` goes there in one step: it opens the repository's root
  with every directory down to the file expanded and the cursor on the file (from a
  directory buffer, on that directory, expanded as it was). Only the files Horizon indexed
  are there: sources, mostly, not the build files or the README. `mappings` renames the
  three keys, or leaves one (or all, with `mappings = false`) unmapped
  (`require("horizon").open_parent()`, `.open_entry()` and `.reveal()` are what they
  call). Directory buffers have the filetype `horizon`.
- From a file, `-` and `_` open the tree in a window of its own on the left, 40 columns
  wide, and go back to it if the tab has one already. `<CR>` there opens a file in the
  window you came from, beside it. `tree = { split = "right" }` puts it on the right,
  `width` sets its width, and `split = false` opens directories in the current window
  instead. A directory you open yourself (`:e horizon://owner/name@sha/`) stays in its
  window, as does everything opened from it. When `mini.icons` or `nvim-web-devicons` is
  installed, the tree displays its icons alongside entries (`icons = false` turns them
  off, or pass a `function(entry)` returning `icon, hl_group`).
- A `horizon://` buffer gets its language's filetype, for highlighting. If your language
  server attaches by filetype (nvim-metals, nvim-jdtls), have it skip buffers whose name
  starts with `horizon://`: there is no file behind them for it to read.
- A request Horizon takes a while over (a second or two, usually) shows as a progress
  message, `Horizon: finding references`, on Neovim 0.12 and later. If something else
  already shows LSP progress (fidget.nvim, your statusline's `vim.lsp.status()`), set
  `progress = false` so it is not shown twice. Older versions get the `LspProgress`
  events only.
- `:HorizonSearch {text}` searches the files of every repository you can see, each at its
  default branch, into the quickfix list (`:HorizonSearch! {regex}` for an RE2 regex).
  It finds what symbols do not: config keys, Kafka topics, routes, SQL, build files. From
  Lua, `require("horizon").search_text(text, { path = "*.conf", excludeRepository =
  "owner/name", caseSensitive = true })` takes the request's other options.
- `require("horizon").read_files(files, function(err, read) end)` reads several files in
  one request, for a picker's previews, say. Each file is `{ repository = "owner/name",
  path = ..., revision = ... }`. A revision is a branch, tag or commit. Leave it out for
  the default branch, or, in your own repository, for the newest indexed ancestor of
  `HEAD`. Each answer is `{ uri, commit, text, languageId }` or `{ error }`, in the order
  asked. `require("horizon").request(method, params, handler)` sends any other Horizon
  request, starting the server if none runs.
- `:HorizonFiles {owner/name} {query}` lists the files of a repository whose path contains
  the query, shortest paths first, into the quickfix list: `:HorizonFiles acme/billing
  application.conf`. It searches the repository's default branch, or, in your own
  repository, the newest indexed ancestor of `HEAD`. In a `horizon://` buffer,
  `:HorizonFiles {query}` searches that buffer's repository at its commit. It lists 50
  files, or as many as its count, at most 200: `:200HorizonFiles {query}`. When more files
  match than are listed, a message says so: give more of the path, or a count. From Lua,
  `require("horizon").find_files("owner/name", query, { revision = "v1.2.0", limit = 200 })`
  takes a branch, tag or commit as well.
