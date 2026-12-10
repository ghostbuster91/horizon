-- Horizon for Neovim (ADR 0010): runs `horizon lsp` next to the language's own server and
-- opens the `horizon://owner/name@sha/path` locations it answers with, which name files in
-- other repositories rather than files on disk.
--
--   require("horizon").setup({
--     cmd = { "horizon", "lsp" },          -- add "--url", "https://..." if logged in to several
--     filetypes = { "scala", "java", "go" },
--     on_attach = function(client, bufnr) end,  -- your buffer-local mappings, as for any server
--     mappings = { parent = "-", open = "<CR>", reveal = "_" },  -- browsing; false unmaps one
--     tree = { split = "left", width = 40, icons = true },  -- "right", or false for the current window
--     progress = true,  -- Horizon's work-done progress as progress messages (Neovim 0.12)
--   })
--
-- `:HorizonSearch[!] {text}` searches every repository's default branch for the text (a
-- regex with `!`) into the quickfix list; `search_text` and `read_files` are the requests
-- behind it, for pickers and the like. `:HorizonFiles {owner/name} {query}` lists a
-- repository's files whose path contains the query (`find_files`); in a `horizon://`
-- buffer, `:HorizonFiles {query}` searches that buffer's repository at its commit. It lists
-- 50 files, or as many as its count: `:200HorizonFiles {query}`.
--
-- A URI ending in a slash is a directory of that commit, shown as a tree: `-` in a file
-- opens the directory it is in and `-` again its parent, keeping what was expanded; `<CR>`
-- opens the file under the cursor, and expands or collapses the directory under it; `_`
-- opens the repository's root with every directory down to the file expanded. From a file,
-- the tree opens in a window split off on the left, one a tab, and a file opened from
-- there goes back to the window beside it.
--
-- Log in once first: `horizon login --url https://horizon.example.com`.

local M = {}

local SCHEME = "horizon://"

-- The Nix package (`packages.<system>.nvim-plugin`) pins this to its build's binary;
-- `setup({ cmd = ... })` still overrides it.
local HORIZON_BIN = "horizon"

local defaults = {
  cmd = { HORIZON_BIN, "lsp" },
  filetypes = { "scala", "java", "go" },
  -- Buffer-local keys in `horizon://` buffers; false for one leaves it unmapped.
  mappings = {
    parent = "-", -- the directory a file is in, and a directory's parent
    open = "<CR>", -- in a directory: open the file, expand or collapse the directory
    reveal = "_", -- the repository's root, expanded down to this file or directory
  },
  -- Where a directory opened from a file shows: a window split off on this side ("left"
  -- or "right"), `width` columns wide, or with `split = false` the current window.
  -- `icons` shows icons from `mini.icons` or `nvim-web-devicons` when installed; false
  -- turns them off, or pass a function(entry) returning `icon, hl_group`.
  tree = { split = "left", width = 40, icons = true },
  -- A request Horizon takes a while over shows as a progress message. False leaves that
  -- to whatever else shows LSP progress (`LspProgress`, `vim.lsp.status()`).
  progress = true,
}

local config = vim.deepcopy(defaults)

-- How long a server may take to answer `initialize` before a read gives up on it. It is a
-- JVM starting: a couple of seconds, several on a busy machine.
local START_TIMEOUT_MS = 30000

-- Ids of the clients started here. `get_clients` lists a client only once it has
-- initialized, so one that is still starting is found through these.
local started = {}

local function launch(lsp_config, opts)
  local id = vim.lsp.start(lsp_config, opts)
  if id then
    started[id] = true
  end
  return id
end

-- A Horizon client: one that has initialized if there is one, else one still starting.
local function horizon_client()
  local clients = (vim.lsp.get_clients or vim.lsp.get_active_clients)({ name = "horizon" })
  for _, client in ipairs(clients) do
    if not client:is_stopped() then
      return client
    end
  end
  for id in pairs(started) do
    local client = vim.lsp.get_client_by_id(id)
    if client and not client:is_stopped() then
      return client
    end
    started[id] = nil
  end
  return nil
end

-- Calls back once a client's `initialize` is answered, before which the server refuses
-- `horizon/readFile`: with true then, with false if the client stopped or took too long.
-- Nothing waits meanwhile, so Neovim stays usable while the server starts.
local function when_initialized(client, callback)
  local timer = vim.uv.new_timer()
  local deadline = vim.uv.hrtime() + START_TIMEOUT_MS * 1e6
  local settled = false
  timer:start(
    20,
    20,
    vim.schedule_wrap(function()
      if settled then
        return
      end
      local stopped = client:is_stopped()
      if client.initialized or stopped or vim.uv.hrtime() > deadline then
        settled = true
        timer:stop()
        timer:close()
        callback(client.initialized and not stopped)
      end
    end)
  )
end

local function git_root(bufnr)
  local name = vim.api.nvim_buf_get_name(bufnr)
  if name == "" then
    return nil
  end
  local found = vim.fs.find(".git", { upward = true, path = vim.fs.dirname(name) })[1]
  return found and vim.fs.dirname(found) or nil
end

local function start(bufnr)
  local root = git_root(bufnr)
  if not root then
    return nil
  end
  return launch({
    name = "horizon",
    cmd = config.cmd,
    on_attach = config.on_attach,
    root_dir = root,
    workspace_folders = { { uri = vim.uri_from_fname(root), name = vim.fs.basename(root) } },
  }, { bufnr = bufnr })
end

-- A directory's URI ends in a slash, `horizon://owner/name@sha/dir/`, and the repository
-- root's is `horizon://owner/name@sha/`. A file's never ends in one.
local function is_directory(uri)
  return uri:sub(-1) == "/"
end

-- Server-rendered URIs lowercase the commit SHA; normalize before comparing against a
-- buffer name the user may have opened with uppercase hex.
local function canonical_uri(uri)
  return (uri:gsub("^(horizon://[^/]+/[^/@]+@)([0-9a-fA-F]+)(/)", function(head, sha, slash)
    return head .. sha:lower() .. slash
  end, 1))
end

-- Decodes `%XX` escapes in a URI path segment, leaving NUL bytes untouched.
local function percent_decode(text)
  return (text:gsub("%%(%x%x)", function(hex)
    local byte = tonumber(hex, 16)
    return byte ~= 0 and string.char(byte) or ("%" .. hex)
  end))
end

-- The decoded repository-relative path in a `horizon://` URI, or nil for a repository root.
local function repo_path(uri)
  local path = uri:match("^horizon://[^/]+/[^/@]+@[^/]+/(.+)$")
  return path and percent_decode(path) or nil
end

-- On Neovim 0.10 `vim.lsp.start` ignores `attach = false` and attaches to the directory
-- buffer; detach it so tree renders do not send `didChange` and user `on_attach` skips it.
local function on_attach_detached(client, bufnr)
  if is_directory(vim.api.nvim_buf_get_name(bufnr)) then
    vim.schedule(function()
      if vim.api.nvim_buf_is_valid(bufnr) and vim.lsp.buf_is_attached(bufnr, client.id) then
        vim.lsp.buf_detach_client(bufnr, client.id)
      end
    end)
    return
  end
  if config.on_attach then
    config.on_attach(client, bufnr)
  end
end

-- A client with no workspace, for reading a `horizon://` document when no client runs:
-- that takes no checkout, as in `nvim horizon://owner/name@sha/path` from any directory.
-- `read_remote` attaches it once the buffer has its text. Neovim 0.10 has no `attach` and
-- attaches now, which only opens a file on the server before its text is there.
local function start_detached(bufnr)
  local id = launch(
    { name = "horizon", cmd = config.cmd, on_attach = on_attach_detached },
    { bufnr = bufnr, attach = false }
  )
  return id and vim.lsp.get_client_by_id(id) or nil
end

-- Marks a `horizon://` buffer that is waiting for its server, without touching its text.
local loading = vim.api.nvim_create_namespace("horizon.loading")

local function set_loading(bufnr, message)
  vim.api.nvim_buf_clear_namespace(bufnr, loading, 0, -1)
  vim.api.nvim_buf_set_extmark(bufnr, loading, 0, 0, {
    virt_text = { { message, "Comment" } },
    virt_text_pos = "overlay",
  })
end

-- URIs opened by this plugin where nothing jumps to a line right after `:edit` (e.g. a
-- file opened from a tree), so `read_remote` fetches them asynchronously without blocking
-- Neovim's UI or progress messages.
local async_reads = {}

local function edit_async(uri)
  local key = canonical_uri(uri)
  local prev = async_reads[key]
  async_reads[key] = true
  local ok, err = pcall(vim.cmd.edit, vim.fn.fnameescape(uri))
  async_reads[key] = prev
  if not ok then
    error(err)
  end
end

local function fail(uri, why)
  vim.notify("horizon: cannot open " .. uri .. ": " .. why, vim.log.levels.ERROR)
end

-- The directory a `horizon://` URI is in: a file's own, a directory's parent, and nil for
-- the repository's root. Path segments are percent-encoded, so a slash always separates two.
local function parent_of(uri)
  local parent = uri:gsub("[^/]+/?$", "")
  if parent == uri or not parent:match("^horizon://[^/]+/[^/]+/") then
    return nil
  end
  return parent
end

local function map(bufnr, key, action, desc)
  if type(key) == "string" and key ~= "" then
    vim.keymap.set("n", key, action, { buffer = bufnr, silent = true, desc = desc })
  end
end

-- Sets a read-only buffer's lines. A tree is drawn again on every expansion, and changing
-- a buffer that is still `readonly` makes Neovim warn (W10).
local function replace_lines(bufnr, lines)
  vim.bo[bufnr].readonly = false
  vim.bo[bufnr].modifiable = true
  vim.api.nvim_buf_set_lines(bufnr, 0, -1, false, lines)
  vim.bo[bufnr].modified = false
  vim.bo[bufnr].modifiable = false
  vim.bo[bufnr].readonly = true
end

-- Method-call syntax from Neovim 0.11 on; the field-call form is gone in later versions.
local METHOD_CALLS = vim.fn.has("nvim-0.11") == 1

local function request(client, method, params, handler, bufnr)
  if METHOD_CALLS then
    return client:request(method, params, handler, bufnr)
  else
    return client.request(method, params, handler, bufnr)
  end
end

-- A directory buffer is a tree: its own entries, and under each directory that was
-- expanded, that directory's. By buffer: `nodes` are the top entries, `rows` and `cols` the
-- node and the column of its name on each line as last drawn, `pending` the directories
-- being asked for. A node is `{ uri, name, path, label, directory, expanded, children }`;
-- `children` outlive a collapse, so expanding again asks nothing.
local trees = {}

local listing = vim.api.nvim_create_namespace("horizon.listing")

-- A `horizon/listFiles` answer as nodes. Only entries naming a `horizon://` URI are kept,
-- whatever the server sent.
local function nodes_of(result)
  local nodes = {}
  for _, entry in ipairs(type(result.entries) == "table" and result.entries or {}) do
    if
      type(entry) == "table"
      and type(entry.name) == "string"
      and type(entry.uri) == "string"
      and vim.startswith(entry.uri, SCHEME)
    then
      local directory = entry.isDirectory == true
      local name = entry.name:gsub("[\r\n]", " ")
      local path = repo_path(entry.uri)
      if path and directory then
        path = path:gsub("/+$", "")
      end
      nodes[#nodes + 1] = {
        uri = entry.uri,
        name = name,
        path = path,
        label = name .. (directory and "/" or ""),
        directory = directory,
      }
    end
  end
  return nodes
end

-- Resolves the icon provider for the tree: a user function if given, else `mini.icons`
-- (once set up, i.e. `_G.MiniIcons`) or `nvim-web-devicons` when installed, else nil.
local function resolve_icon_provider()
  local setting = defaults.tree.icons
  if type(config.tree) == "table" and config.tree.icons ~= nil then
    setting = config.tree.icons
  end
  if setting == false then
    return nil
  end
  if type(setting) == "function" then
    return setting
  end
  if setting ~= true then
    return nil
  end
  local mini = type(_G.MiniIcons) == "table" and _G.MiniIcons or nil
  if not mini then
    local ok, loaded = pcall(require, "mini.icons")
    if ok and type(_G.MiniIcons) == "table" then
      mini = type(loaded) == "table" and loaded or _G.MiniIcons
    end
  end
  if mini and type(mini.get) == "function" then
    return function(entry)
      local category = entry.directory and "directory" or "file"
      local ok, icon, hl = pcall(mini.get, category, entry.path or entry.name)
      if ok and type(icon) == "string" and icon ~= "" then
        return icon, type(hl) == "string" and hl or nil
      end
      return nil
    end
  end
  local ok_dev, devicons = pcall(require, "nvim-web-devicons")
  if ok_dev and type(devicons) == "table" and type(devicons.get_icon) == "function" then
    return function(entry)
      if entry.directory then
        return nil
      end
      local ok, icon, hl = pcall(devicons.get_icon, entry.name, nil, { default = true })
      if ok and type(icon) == "string" and icon ~= "" then
        return icon, type(hl) == "string" and hl or nil
      end
      return nil
    end
  end
  return nil
end

-- The line a node is drawn on, by its URI.
local function row_of(tree, uri)
  local wanted = canonical_uri(uri)
  for row, node in ipairs(tree.rows) do
    if canonical_uri(node.uri) == wanted then
      return row
    end
  end
  return nil
end

local function put_cursor(bufnr, tree, uri, win)
  local row = row_of(tree, uri)
  if not row then
    return
  end
  if win and vim.api.nvim_win_is_valid(win) and vim.api.nvim_win_get_buf(win) == bufnr then
    vim.api.nvim_win_set_cursor(win, { row, tree.cols[row] })
    return
  end
  local current = vim.api.nvim_get_current_win()
  if vim.api.nvim_win_get_buf(current) == bufnr then
    vim.api.nvim_win_set_cursor(current, { row, tree.cols[row] })
  end
end

-- Draws a directory buffer's tree: one entry a line, a directory ending in a slash behind a
-- marker saying whether it is expanded, its entries indented under it. Each window's cursor
-- stays on the entry it was on.
local function render(bufnr)
  local tree = trees[bufnr]
  local under_cursor = {}
  for _, win in ipairs(vim.fn.win_findbuf(bufnr)) do
    under_cursor[win] = tree.rows[vim.api.nvim_win_get_cursor(win)[1]]
  end
  local rows, cols, lines = {}, {}, {}
  local function draw(nodes, depth)
    for _, node in ipairs(nodes) do
      local marker = node.directory and (node.expanded and "▾ " or "▸ ") or "  "
      local prefix = string.rep("  ", depth) .. marker
      rows[#rows + 1] = node
      cols[#cols + 1] = #prefix
      lines[#lines + 1] = prefix .. node.label
      if node.expanded and node.children then
        draw(node.children, depth + 1)
      end
    end
  end
  draw(tree.nodes, 0)
  tree.rows, tree.cols = rows, cols
  replace_lines(bufnr, lines)
  vim.api.nvim_buf_clear_namespace(bufnr, listing, 0, -1)
  local icon_of = resolve_icon_provider()
  for row, node in ipairs(rows) do
    if node.directory then
      vim.api.nvim_buf_set_extmark(bufnr, listing, row - 1, 0, {
        end_col = #lines[row],
        hl_group = "Directory",
      })
    end
    if icon_of then
      local ok, icon, hl = pcall(icon_of, {
        name = node.name,
        path = node.path,
        uri = node.uri,
        directory = node.directory,
        expanded = node.expanded == true,
      })
      local glyph = ok and type(icon) == "string" and icon:gsub("[\r\n]", " "):gsub("%s+$", "") or ""
      if glyph ~= "" then
        local chunks = { type(hl) == "string" and hl ~= "" and { glyph, hl } or { glyph }, { " " } }
        vim.api.nvim_buf_set_extmark(bufnr, listing, row - 1, cols[row], {
          virt_text = chunks,
          virt_text_pos = "inline",
          hl_mode = "combine",
        })
      end
    end
  end
  for win, node in pairs(under_cursor) do
    local row = row_of(tree, node.uri)
    if row then
      vim.api.nvim_win_set_cursor(win, { row, cols[row] })
    end
  end
end

-- What `open_parent` left, by the directory it opened: the URI it left, and from a
-- directory buffer its tree and the entry the cursor was on.
local came_from = {}

-- Finishes `open_parent` in the directory buffer it opened. The directory that was left is
-- shown expanded as it was, so going up widens the tree rather than starting it over, and
-- the cursor goes back on the entry it was on. Returns true when it rendered `bufnr`.
local function arrive(bufnr, force_render)
  local uri = vim.api.nvim_buf_get_name(bufnr)
  local from, tree = came_from[uri], trees[bufnr]
  if not from or not tree then
    return false
  end
  came_from[uri] = nil
  local wanted = canonical_uri(from.uri)
  local changed = false
  for _, node in ipairs(tree.nodes) do
    if canonical_uri(node.uri) == wanted and node.directory and from.nodes then
      node.children, node.expanded = from.nodes, true
      changed = true
    end
  end
  local rendered = changed or force_render == true
  if rendered then
    render(bufnr)
  end
  put_cursor(bufnr, tree, from.uri, from.win)
  if from.focus then
    put_cursor(bufnr, tree, from.focus, from.win)
  end
  return rendered
end

-- Which side `tree.split` opens the tree window on, or nil for the current window.
local function tree_split()
  local split = type(config.tree) == "table" and config.tree.split or nil
  return (split == "left" or split == "right") and split or nil
end

local function tree_width()
  local width = type(config.tree) == "table" and tonumber(config.tree.width) or nil
  return width and width >= 1 and math.floor(width) or defaults.tree.width
end

-- The tree window is marked by a window variable: one a tab, made by `enter_tree_window`.
local function is_tree_window(win)
  return vim.w[win].horizon_tree == true
end

local TREE_WINDOW_OPTIONS =
  { winfixwidth = true, number = false, relativenumber = false, wrap = false, signcolumn = "no" }

-- Makes current the window a directory opens in, and returns it, whether it was split off
-- just now, and the window current before. That is the current window if `tree.split` is
-- off or it shows a directory already, else the tab's tree window, split off if it has none.
local function enter_tree_window()
  local current = vim.api.nvim_get_current_win()
  local split = tree_split()
  local name = vim.api.nvim_buf_get_name(0)
  if not split or is_tree_window(current) or (vim.startswith(name, SCHEME) and is_directory(name)) then
    return current, false, current
  end
  for _, win in ipairs(vim.api.nvim_tabpage_list_wins(0)) do
    if is_tree_window(win) then
      vim.api.nvim_set_current_win(win)
      return win, false, current
    end
  end
  vim.cmd((split == "right" and "botright" or "topleft") .. " vsplit")
  local win = vim.api.nvim_get_current_win()
  vim.w[win].horizon_tree = true
  for option, value in pairs(TREE_WINDOW_OPTIONS) do
    vim.wo[win][option] = value
  end
  vim.api.nvim_win_set_width(win, tree_width())
  return win, true, current
end

-- Makes current the window a file opened from the tree window goes to: the one last used,
-- else another in the tab, else one split off beside the tree window.
local function enter_file_window(tree_win)
  local candidates = { vim.fn.win_getid(vim.fn.winnr("#")) }
  vim.list_extend(candidates, vim.api.nvim_tabpage_list_wins(0))
  for _, win in ipairs(candidates) do
    if
      win ~= 0
      and win ~= tree_win
      and vim.api.nvim_win_is_valid(win)
      and not is_tree_window(win)
      and vim.api.nvim_win_get_config(win).relative == ""
    then
      vim.api.nvim_set_current_win(win)
      return
    end
  end
  vim.cmd((tree_split() == "right" and "topleft" or "botright") .. " vsplit")
  local win = vim.api.nvim_get_current_win()
  -- A split copies the tree window's options, which are not for a file.
  vim.w[win].horizon_tree = nil
  for option in pairs(TREE_WINDOW_OPTIONS) do
    vim.wo[win][option] = vim.go[option]
  end
  vim.api.nvim_win_set_width(tree_win, tree_width())
end

-- Shows directory `uri` in the window `enter_tree_window` picks, to be finished with
-- `state` from `pending[uri]`; `state.win` is filled in with that window. A window that
-- shows it already is left as it is, since editing it again would read it again.
local function open_directory(uri, pending, state)
  local win, created, from = enter_tree_window()
  state.win = win
  pending[uri] = state
  if vim.api.nvim_buf_get_name(vim.api.nvim_win_get_buf(win)) == uri then
    return
  end
  local ok, err = pcall(vim.cmd.edit, vim.fn.fnameescape(uri))
  if not ok then
    pending[uri] = nil
    if created and vim.api.nvim_win_is_valid(win) then
      vim.api.nvim_win_close(win, true)
    end
    if vim.api.nvim_win_is_valid(from) then
      vim.api.nvim_set_current_win(from)
    end
    error(err)
  end
end

-- Opens the directory the current `horizon://` buffer is in, a directory's parent included.
function M.open_parent()
  local bufnr = vim.api.nvim_get_current_buf()
  local uri = vim.api.nvim_buf_get_name(bufnr)
  local parent = vim.startswith(uri, SCHEME) and parent_of(uri) or nil
  if not parent then
    return
  end
  local tree = trees[bufnr]
  local focus = tree and tree.rows[vim.api.nvim_win_get_cursor(0)[1]]
  open_directory(parent, came_from, {
    uri = uri,
    -- A copy: this buffer keeps its own tree, to come back to.
    nodes = tree and vim.deepcopy(tree.nodes) or nil,
    focus = focus and focus.uri or nil,
  })
  -- A directory that was still loaded is not read again, so nothing else finishes this.
  arrive(vim.api.nvim_get_current_buf(), false)
end

-- What `reveal` is to do in the repository root it opened, by that root's URI: the
-- directories to expand, top down, the entry to put the cursor on, the window, and the
-- listings of `horizon/listAncestors` once they are there.
local reveals = {}

-- Finishes a reveal in the root's buffer; defined with `reveal`.
local resume_reveal

-- Drops what was to finish in a directory buffer that will not show its listing.
local function forget(uri)
  came_from[uri] = nil
  reveals[uri] = nil
end

-- Sends a request to a Horizon client, starting one if none runs, without waiting for it:
-- `handler(err, result)` gets the answer, as for any `client:request`.
function M.request(method, params, handler, bufnr)
  bufnr = bufnr or vim.api.nvim_get_current_buf()
  local client = horizon_client() or start_detached(bufnr)
  if not client then
    handler({ message = "the Horizon language server could not be started" })
    return
  end
  local function send()
    local ok = request(client, method, params, handler, bufnr)
    if not ok then
      handler({ message = "the Horizon language server is not running" })
    end
  end
  if client.initialized then
    send()
    return
  end
  when_initialized(client, function(ready)
    if ready then
      send()
    else
      handler({ message = "the Horizon language server did not start" })
    end
  end)
end

-- Under the cursor of a directory buffer: opens a file, and expands a directory in place
-- or collapses it again.
function M.open_entry()
  local bufnr = vim.api.nvim_get_current_buf()
  local tree = trees[bufnr]
  local node = tree and tree.rows[vim.api.nvim_win_get_cursor(0)[1]]
  if not node then
    return
  end
  if not node.directory then
    local win = vim.api.nvim_get_current_win()
    if is_tree_window(win) then
      enter_file_window(win)
    end
    edit_async(node.uri)
  elseif node.expanded or node.children then
    node.expanded = not node.expanded
    render(bufnr)
  elseif not tree.pending[node] then
    tree.pending[node] = true
    M.request("horizon/listFiles", { uri = node.uri }, function(err, result)
      tree.pending[node] = nil
      -- Read again or gone meanwhile: the answer is for a tree nobody shows.
      if trees[bufnr] ~= tree or not vim.api.nvim_buf_is_loaded(bufnr) then
        return
      end
      if err or type(result) ~= "table" then
        fail(node.uri, err and err.message or "not found in Horizon")
        return
      end
      node.children, node.expanded = nodes_of(result), true
      render(bufnr)
    end, bufnr)
  end
end

-- Detects a `horizon://` buffer's filetype from its path in the repository and its
-- contents, falling back to the server's `languageId` when Neovim has no match.
local function set_filetype(bufnr, uri, language_id)
  local detected, on_detect = vim.filetype.match({
    filename = repo_path(uri) or uri,
    buf = bufnr,
  })
  if detected then
    if on_detect then
      on_detect(bufnr)
    end
    vim.bo[bufnr].filetype = detected
    return
  end
  if type(language_id) == "string" and language_id:match("^[%w_%+%-]+$") then
    vim.bo[bufnr].filetype = language_id
  end
end

-- Puts a `horizon/readFile` answer in the buffer, read-only, and keeps the Horizon client
-- attached so navigation continues from inside it. Attaching is also what runs `on_attach`
-- for the buffer, which has its text and filetype by then.
local function show_file(bufnr, uri, client, file)
  local lines = vim.split(file.text, "\n", { plain = true })
  if lines[#lines] == "" then
    table.remove(lines)
  end
  for i, line in ipairs(lines) do
    lines[i] = line:gsub("\r$", "")
  end
  replace_lines(bufnr, lines)
  set_filetype(bufnr, uri, file.languageId)
  map(bufnr, config.mappings.parent, M.open_parent, "horizon: open the directory")
  map(bufnr, config.mappings.reveal, M.reveal, "horizon: show the file in the repository's tree")
  vim.lsp.buf_attach_client(bufnr, client.id)
end

-- Puts a `horizon/listFiles` answer in the buffer, as a tree with nothing expanded yet.
local function show_directory(bufnr, uri, _, result)
  trees[bufnr] = { nodes = nodes_of(result), rows = {}, cols = {}, pending = {} }
  if not arrive(bufnr, true) then
    render(bufnr)
  end
  vim.bo[bufnr].filetype = "horizon"
  map(bufnr, config.mappings.open, M.open_entry, "horizon: open the file, or expand the directory")
  map(bufnr, config.mappings.parent, M.open_parent, "horizon: open the parent directory")
  map(bufnr, config.mappings.reveal, M.reveal, "horizon: show the directory in the repository's tree")
  if #trees[bufnr].nodes == 0 then
    reveals[uri] = nil
    fail(uri, "Horizon has no indexed files there")
    return
  end
  resume_reveal(bufnr)
end

-- Hands a server's answer for a buffer to `show`, or reports why there is none.
local function answered(bufnr, uri, client, err, result, show)
  if not vim.api.nvim_buf_is_loaded(bufnr) then
    forget(uri)
    return
  end
  vim.api.nvim_buf_clear_namespace(bufnr, loading, 0, -1)
  if err or type(result) ~= "table" then
    forget(uri)
    fail(uri, err and err.message or "not found in Horizon")
    return
  end
  show(bufnr, uri, client, result)
end

-- Reads a `horizon://` buffer from the Horizon server, starting one if none runs: a file's
-- text, or a directory's listing for a URI ending in a slash.
--
-- From a server that already answers, a file read is waited for unless `async_reads` marks
-- it: what opened the buffer is usually a jump to a location that server gave, which puts
-- the cursor on a line as soon as this returns. Directories, files opened from a tree, and
-- reads while the server is still starting leave the buffer empty with a loading mark and
-- fill it in once the server answers, so Neovim stays responsive and shows progress while
-- the request is in flight.
local function read_remote(bufnr, uri)
  vim.bo[bufnr].buftype = "nofile"
  vim.bo[bufnr].swapfile = false
  vim.bo[bufnr].modifiable = false
  local revealing = reveals[uri]
  if revealing and revealing.asking then
    -- `reveal` asked for every directory above its file, this root among them: it is shown
    -- from that answer rather than read twice.
    revealing.deferred = true
    set_loading(bufnr, "Horizon: listing the directories…")
    return
  end
  local client = horizon_client() or start_detached(bufnr)
  if not client then
    forget(uri)
    fail(uri, "the Horizon language server could not be started")
    return
  end
  local directory = is_directory(uri)
  local method = directory and "horizon/listFiles" or "horizon/readFile"
  local show = directory and show_directory or show_file
  local params = { uri = uri }
  local async = directory or async_reads[canonical_uri(uri)]
  if client.initialized and not async then
    local response, sync_err
    if METHOD_CALLS then
      response, sync_err = client:request_sync(method, params, 10000, bufnr)
    else
      response, sync_err = client.request_sync(method, params, 10000, bufnr)
    end
    local err = (response and response.err) or (sync_err and { message = sync_err })
    answered(bufnr, uri, client, err, response and response.result, show)
    return
  end
  local loading_message = directory and "Horizon: listing the directory…"
    or "Horizon: reading the file…"
  local function send()
    set_loading(bufnr, loading_message)
    local ok = request(client, method, params, function(err, result)
      answered(bufnr, uri, client, err, result, show)
    end, bufnr)
    if not ok then
      answered(
        bufnr,
        uri,
        client,
        { message = "the Horizon language server is not running" },
        nil,
        show
      )
    end
  end
  if client.initialized then
    send()
    return
  end
  set_loading(bufnr, "Horizon: starting the language server…")
  when_initialized(client, function(ready)
    if not vim.api.nvim_buf_is_loaded(bufnr) then
      forget(uri)
      return
    end
    if not ready then
      forget(uri)
      vim.api.nvim_buf_clear_namespace(bufnr, loading, 0, -1)
      fail(uri, "the Horizon language server did not start (its output is in Neovim's LSP log)")
      return
    end
    send()
  end)
end

local function find_node(nodes, uri)
  local wanted = canonical_uri(uri)
  for _, node in ipairs(nodes or {}) do
    if canonical_uri(node.uri) == wanted then
      return node
    end
  end
  return nil
end

-- The loaded buffer named `uri`, if any.
local function loaded_buffer(uri)
  for _, bufnr in ipairs(vim.api.nvim_list_bufs()) do
    if vim.api.nvim_buf_is_loaded(bufnr) and vim.api.nvim_buf_get_name(bufnr) == uri then
      return bufnr
    end
  end
  return nil
end

-- Whether a root's tree lacks a listing on the way down `dirs`, which only Horizon can fill
-- in. A directory missing from a listing it has is not that: no answer would add it.
local function lacks_listing(tree, dirs)
  if not tree then
    return true
  end
  local nodes = tree.nodes
  for _, dir in ipairs(dirs) do
    local node = find_node(nodes, dir)
    if not node or not node.directory then
      return false
    end
    if not node.children then
      return true
    end
    nodes = node.children
  end
  return false
end

-- Asks `horizon/listAncestors` for every directory above the reveal's target, in one
-- request, and goes on with the reveal of `root` once it is answered: in the root's buffer
-- if it is waiting for the root's own listing (`deferred`), else from its tree.
local function ask_ancestors(root, wanted)
  wanted.asking = true
  M.request("horizon/listAncestors", { uri = wanted.target }, function(err, result)
    wanted.asking = false
    if err or type(result) ~= "table" then
      wanted.error = err and err.message or "not found in Horizon"
    else
      wanted.listings = {}
      for _, listing in ipairs(type(result.directories) == "table" and result.directories or {}) do
        if type(listing) == "table" and type(listing.uri) == "string" then
          wanted.listings[canonical_uri(listing.uri)] = listing
        end
      end
    end
    if reveals[root] ~= wanted then
      -- Superseded, or gone. A read of the root it was holding back goes to the reveal now
      -- asking, or is made now.
      local current = reveals[root]
      if wanted.deferred and current and current.asking then
        current.deferred = true
      elseif wanted.deferred and vim.api.nvim_buf_is_loaded(wanted.bufnr) then
        read_remote(wanted.bufnr, root)
      end
      return
    end
    -- Answered at once, before the root was opened, which then goes on with the reveal.
    if not wanted.bufnr then
      return
    end
    if not wanted.deferred then
      resume_reveal(wanted.bufnr)
      return
    end
    wanted.deferred = nil
    local own = wanted.listings and wanted.listings[canonical_uri(root)]
    if own then
      answered(wanted.bufnr, root, nil, nil, own, show_directory)
    else
      read_remote(wanted.bufnr, root)
    end
  end)
end

-- Finishes `reveal` in the repository root's buffer once it has its tree and every listing
-- it asked for: expands each directory on the way down, then draws the tree once, with the
-- cursor on the target, or on the deepest directory reached if the way stopped.
function resume_reveal(bufnr)
  local uri = vim.api.nvim_buf_get_name(bufnr)
  local wanted, tree = reveals[uri], trees[bufnr]
  if not wanted or not tree or wanted.asking then
    return
  end
  local nodes, reached = tree.nodes, nil
  local function stop(why)
    reveals[uri] = nil
    render(bufnr)
    put_cursor(bufnr, tree, reached, wanted.win)
    fail(wanted.target, why)
  end
  for _, dir in ipairs(wanted.dirs) do
    local node = find_node(nodes, dir)
    if not node or not node.directory then
      return stop("Horizon has no indexed files at " .. dir)
    end
    if not node.children then
      local listing = wanted.listings and wanted.listings[canonical_uri(dir)]
      if listing then
        node.children = nodes_of(listing)
      elseif not wanted.listings and not wanted.error then
        -- Listed when the reveal began, collapsed out of the tree since: asked now.
        return ask_ancestors(uri, wanted)
      else
        return stop(wanted.error or ("Horizon has no indexed files at " .. dir))
      end
    end
    node.expanded = true
    nodes, reached = node.children, node.uri
  end
  reveals[uri] = nil
  local target = find_node(nodes, wanted.target)
  if target and target.directory and wanted.nodes then
    target.children, target.expanded = wanted.nodes, true
  end
  render(bufnr)
  put_cursor(bufnr, tree, target and (wanted.focus or wanted.target) or reached, wanted.win)
end

-- Opens the repository root of the current `horizon://` buffer as a tree, with every
-- directory down to the buffer's file expanded and the cursor on that file. From a
-- directory buffer, that directory is shown expanded as it was, the cursor on the same entry.
-- What the root's tree does not hold yet comes in one `horizon/listAncestors`, sent before
-- the root opens so that a root not loaded yet is drawn from the same answer.
function M.reveal()
  local bufnr = vim.api.nvim_get_current_buf()
  local uri = vim.api.nvim_buf_get_name(bufnr)
  if not vim.startswith(uri, SCHEME) then
    return
  end
  -- The directories above `uri`, from the root down; each path segment is its own.
  local dirs = {}
  local dir = parent_of(uri)
  while dir do
    table.insert(dirs, 1, dir)
    dir = parent_of(dir)
  end
  local root = table.remove(dirs, 1)
  if not root then
    return -- the root itself
  end
  local tree = trees[bufnr]
  local focus = tree and tree.rows[vim.api.nvim_win_get_cursor(0)[1]]
  local wanted = {
    dirs = dirs,
    target = uri,
    -- A copy: this buffer keeps its own tree, to come back to.
    nodes = tree and vim.deepcopy(tree.nodes) or nil,
    focus = focus and focus.uri or nil,
  }
  local root_buffer = loaded_buffer(root)
  if lacks_listing(root_buffer and trees[root_buffer], dirs) then
    ask_ancestors(root, wanted)
  end
  open_directory(root, reveals, wanted)
  wanted.bufnr = vim.api.nvim_get_current_buf()
  -- Read already, or just now; else `show_directory` or the answer goes on with it.
  resume_reveal(wanted.bufnr)
end

-- `horizon/searchText`: `query` in every repository's default branch, into the quickfix
-- list. `opts` are the request's other parameters: `regex`, `caseSensitive`,
-- `repository`, `excludeRepository` (`owner/name`), `path` (a substring or a glob) and
-- `limit` (at most 200).
function M.search_text(query, opts)
  local params = vim.tbl_extend("force", opts or {}, { query = query })
  M.request("horizon/searchText", params, function(err, result)
    if err or type(result) ~= "table" then
      vim.notify(
        "horizon: search failed: " .. (err and err.message or "no answer"),
        vim.log.levels.ERROR
      )
      return
    end
    local items = {}
    for _, match in ipairs(type(result.matches) == "table" and result.matches or {}) do
      local location = type(match) == "table" and match.location or nil
      if
        type(location) == "table"
        and type(location.uri) == "string"
        and vim.startswith(location.uri, SCHEME)
        and type(location.range) == "table"
      then
        local start = location.range.start or {}
        items[#items + 1] = {
          filename = location.uri,
          lnum = (tonumber(start.line) or 0) + 1,
          -- LSP counts UTF-16 units and quickfix bytes; the two agree on ASCII lines.
          col = (tonumber(start.character) or 0) + 1,
          text = type(match.snippet) == "string" and match.snippet:gsub("[\r\n]", " ") or "",
        }
      end
    end
    vim.fn.setqflist({}, " ", { title = "Horizon: " .. query, items = items })
    if #items == 0 then
      vim.notify("horizon: no matches for " .. query, vim.log.levels.INFO)
      return
    end
    if result.truncated then
      vim.notify(
        "horizon: showing the first " .. #items .. " matches; narrow it with repository or path",
        vim.log.levels.INFO
      )
    end
    vim.cmd.copen()
  end)
end

-- `horizon/readFiles`: several files at once, each `{ repository = "owner/name", path = ...,
-- revision = ... }` (no revision is the default branch, or in your own repository the
-- newest indexed ancestor of HEAD). `handler(err, files)` gets one entry per file, in
-- order: `{ uri, commit, text, languageId }` or `{ error }`.
function M.read_files(files, handler)
  M.request("horizon/readFiles", { files = files }, function(err, result)
    handler(err, type(result) == "table" and result.files or nil)
  end)
end

-- `horizon/findFiles`: the files of `repository` (`owner/name`) whose path contains `query`,
-- shortest paths first, into the quickfix list. `opts` are the request's other parameters:
-- `revision` (a branch, tag or commit; none is the default branch, or in your own
-- repository the newest indexed ancestor of HEAD) and `limit` (50, at most 200). A message
-- says when more files matched than are listed.
function M.find_files(repository, query, opts)
  local params = vim.tbl_extend("force", opts or {}, { repository = repository, query = query })
  M.request("horizon/findFiles", params, function(err, result)
    if err then
      vim.notify(
        "horizon: finding files failed: " .. (err.message or "no answer"),
        vim.log.levels.ERROR
      )
      return
    end
    -- `null`: Horizon has no such repository, or no snapshot of it there.
    if type(result) ~= "table" then
      vim.notify(
        "horizon: no snapshot of "
          .. repository
          .. (params.revision and (" at " .. params.revision) or ""),
        vim.log.levels.WARN
      )
      return
    end
    local items = {}
    for _, file in ipairs(type(result.files) == "table" and result.files or {}) do
      if
        type(file) == "table"
        and type(file.uri) == "string"
        and vim.startswith(file.uri, SCHEME)
      then
        -- A file, not a line of it: with a line, reading the buffer in would count as
        -- deleting the line the entry is on.
        items[#items + 1] = {
          filename = file.uri,
          valid = 1,
          text = type(file.path) == "string" and file.path or "",
        }
      end
    end
    vim.fn.setqflist({}, " ", { title = "Horizon files: " .. query, items = items })
    if #items == 0 then
      vim.notify(
        "horizon: no file of " .. repository .. " has " .. query .. " in its path",
        vim.log.levels.INFO
      )
      return
    end
    if result.truncated then
      vim.notify(
        "horizon: showing the first "
          .. #items
          .. " files; more match, so give more of the path, or a count (:200HorizonFiles)",
        vim.log.levels.INFO
      )
    end
    vim.cmd.copen()
  end)
end

-- The repository (`owner/name`) and commit a `horizon://` URI names, or nothing for any
-- other buffer name.
local function snapshot_of(uri)
  local owner, name, commit = uri:match("^horizon://([^/]+)/([^/@]+)@(%x+)/")
  if not owner then
    return nil
  end
  return vim.uri_decode(owner) .. "/" .. vim.uri_decode(name), commit
end

-- `:HorizonFiles {owner/name} {query}`, or with the query alone the repository of the
-- current `horizon://` buffer, at its commit. A count is how many files to list:
-- `:200HorizonFiles {query}`.
local function find_files_command(args)
  local repository, revision = args.fargs[1], nil
  local query = table.concat(args.fargs, " ", 2)
  if query == "" then
    query = args.fargs[1]
    repository, revision = snapshot_of(vim.api.nvim_buf_get_name(0))
    if not repository then
      vim.notify(
        "horizon: name the repository to search: :HorizonFiles owner/name " .. query,
        vim.log.levels.ERROR
      )
      return
    end
  end
  M.find_files(repository, query, {
    revision = revision,
    -- Only a count that was typed: none leaves the limit to Horizon.
    limit = args.range > 0 and args.count > 0 and args.count or nil,
  })
end

-- Horizon's `$/progress` as a progress message (Neovim 0.12's `nvim_echo` kind), by token.
local progress_messages = {}

local function show_progress(args)
  local data = args.data or {}
  local client = data.client_id and vim.lsp.get_client_by_id(data.client_id)
  local params = data.params
  if not client or client.name ~= "horizon" or type(params) ~= "table" then
    return
  end
  local value = params.value
  if type(value) ~= "table" then
    return
  end
  local key = tostring(data.client_id) .. "." .. tostring(params.token)
  if value.kind == "begin" then
    progress_messages[key] = value.message
  end
  local message = value.message or progress_messages[key] or ""
  local done = value.kind == "end"
  if done then
    progress_messages[key] = nil
  end
  vim.api.nvim_echo({ { message } }, false, {
    id = "horizon.progress." .. key,
    kind = "progress",
    source = "horizon",
    title = value.title or "Horizon",
    status = done and "success" or "running",
  })
end

function M.setup(opts)
  config = vim.tbl_deep_extend("force", vim.deepcopy(defaults), opts or {})
  if type(config.mappings) ~= "table" then
    config.mappings = {}
  end
  local group = vim.api.nvim_create_augroup("horizon", { clear = true })

  if config.progress and vim.fn.has("nvim-0.12") == 1 then
    vim.api.nvim_create_autocmd("LspProgress", { group = group, callback = show_progress })
  end

  vim.api.nvim_create_user_command("HorizonSearch", function(args)
    M.search_text(args.args, { regex = args.bang })
  end, { nargs = "+", bang = true, desc = "horizon: search text across repositories (! for a regex)" })

  vim.api.nvim_create_user_command(
    "HorizonFiles",
    find_files_command,
    -- `addr = "other"`: the count is a number of files, not a line of the buffer.
    {
      nargs = "+",
      range = 0,
      addr = "other",
      desc = "horizon: find a repository's files by part of their path (a count is the limit)",
    }
  )

  vim.api.nvim_create_autocmd("FileType", {
    group = group,
    pattern = config.filetypes,
    callback = function(args)
      if not vim.startswith(vim.api.nvim_buf_get_name(args.buf), SCHEME) then
        start(args.buf)
      end
    end,
  })

  vim.api.nvim_create_autocmd("BufReadCmd", {
    group = group,
    pattern = SCHEME .. "*",
    callback = function(args)
      read_remote(args.buf, args.match)
    end,
  })

  vim.api.nvim_create_autocmd({ "BufUnload", "BufWipeout" }, {
    group = group,
    pattern = SCHEME .. "*",
    callback = function(args)
      trees[args.buf] = nil
      forget(vim.api.nvim_buf_get_name(args.buf))
    end,
  })
end

return M
