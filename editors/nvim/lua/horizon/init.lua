-- Horizon for Neovim (ADR 0010): runs `horizon lsp` next to the language's own server and
-- opens the `horizon://owner/name@sha/path` locations it answers with, which name files in
-- other repositories rather than files on disk.
--
--   require("horizon").setup({
--     cmd = { "horizon", "lsp" },          -- add "--url", "https://..." if logged in to several
--     filetypes = { "scala", "java" },
--     on_attach = function(client, bufnr) end,  -- your buffer-local mappings, as for any server
--     mappings = { parent = "-", open = "<CR>" },  -- browsing; false for one unmaps it
--     progress = true,  -- Horizon's work-done progress as progress messages (Neovim 0.12)
--   })
--
-- `:HorizonSearch[!] {text}` searches every repository's default branch for the text (a
-- regex with `!`) into the quickfix list; `search_text` and `read_files` are the requests
-- behind it, for pickers and the like.
--
-- A URI ending in a slash is a directory of that commit, shown as a tree: `-` in a file
-- opens the directory it is in and `-` again its parent, keeping what was expanded; `<CR>`
-- opens the file under the cursor, and expands or collapses the directory under it.
--
-- Log in once first: `horizon login --url https://horizon.example.com`.

local M = {}

local SCHEME = "horizon://"

-- The Nix package (`packages.<system>.nvim-plugin`) pins this to its build's binary;
-- `setup({ cmd = ... })` still overrides it.
local HORIZON_BIN = "horizon"

local defaults = {
  cmd = { HORIZON_BIN, "lsp" },
  filetypes = { "scala", "java" },
  -- Buffer-local keys in `horizon://` buffers; false for one leaves it unmapped.
  mappings = {
    parent = "-", -- the directory a file is in, and a directory's parent
    open = "<CR>", -- in a directory: open the file, expand or collapse the directory
  },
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
-- being asked for. A node is `{ uri, label, directory, expanded, children }`; `children`
-- outlive a collapse, so expanding again asks nothing.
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
      nodes[#nodes + 1] = {
        uri = entry.uri,
        label = entry.name:gsub("[\r\n]", " ") .. (directory and "/" or ""),
        directory = directory,
      }
    end
  end
  return nodes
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
  for row, node in ipairs(rows) do
    if node.directory then
      vim.api.nvim_buf_set_extmark(bufnr, listing, row - 1, 0, {
        end_col = #lines[row],
        hl_group = "Directory",
      })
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

-- Opens the directory the current `horizon://` buffer is in, a directory's parent included.
function M.open_parent()
  local bufnr = vim.api.nvim_get_current_buf()
  local win = vim.api.nvim_get_current_win()
  local uri = vim.api.nvim_buf_get_name(bufnr)
  local parent = vim.startswith(uri, SCHEME) and parent_of(uri) or nil
  if not parent then
    return
  end
  local tree = trees[bufnr]
  local focus = tree and tree.rows[vim.api.nvim_win_get_cursor(0)[1]]
  came_from[parent] = {
    uri = uri,
    win = win,
    -- A copy: this buffer keeps its own tree, to come back to.
    nodes = tree and vim.deepcopy(tree.nodes) or nil,
    focus = focus and focus.uri or nil,
  }
  local ok, err = pcall(vim.cmd.edit, vim.fn.fnameescape(parent))
  if not ok then
    came_from[parent] = nil
    error(err)
  end
  -- A directory that was still loaded is not read again, so nothing else finishes this.
  arrive(vim.api.nvim_get_current_buf(), false)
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
    vim.cmd.edit(vim.fn.fnameescape(node.uri))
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

-- Puts a `horizon/readFile` answer in the buffer, read-only, and keeps the Horizon client
-- attached so navigation continues from inside it. Attaching is also what runs `on_attach`
-- for the buffer, which has its text and filetype by then.
local function show_file(bufnr, _, client, file)
  local lines = vim.split(file.text, "\n", { plain = true })
  if lines[#lines] == "" then
    table.remove(lines)
  end
  for i, line in ipairs(lines) do
    lines[i] = line:gsub("\r$", "")
  end
  replace_lines(bufnr, lines)
  local language_id = file.languageId
  if type(language_id) == "string" and language_id:match("^[%w_%+%-]+$") then
    vim.bo[bufnr].filetype = language_id
  end
  map(bufnr, config.mappings.parent, M.open_parent, "horizon: open the directory")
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
  if #trees[bufnr].nodes == 0 then
    fail(uri, "Horizon has no indexed files there")
  end
end

-- Hands a server's answer for a buffer to `show`, or reports why there is none.
local function answered(bufnr, uri, client, err, result, show)
  if not vim.api.nvim_buf_is_loaded(bufnr) then
    came_from[uri] = nil
    return
  end
  vim.api.nvim_buf_clear_namespace(bufnr, loading, 0, -1)
  if err or type(result) ~= "table" then
    came_from[uri] = nil
    fail(uri, err and err.message or "not found in Horizon")
    return
  end
  show(bufnr, uri, client, result)
end

-- Reads a `horizon://` buffer from the Horizon server, starting one if none runs: a file's
-- text, or a directory's listing for a URI ending in a slash.
--
-- From a server that already answers, the read is waited for: what opened the buffer is
-- usually a jump to a location that server gave, which puts the cursor on a line as soon
-- as this returns. A server still starting takes seconds, so then the buffer is left empty
-- and filled in once the server answers.
local function read_remote(bufnr, uri)
  vim.bo[bufnr].buftype = "nofile"
  vim.bo[bufnr].swapfile = false
  vim.bo[bufnr].modifiable = false
  local client = horizon_client() or start_detached(bufnr)
  if not client then
    came_from[uri] = nil
    fail(uri, "the Horizon language server could not be started")
    return
  end
  local method = is_directory(uri) and "horizon/listFiles" or "horizon/readFile"
  local show = is_directory(uri) and show_directory or show_file
  local params = { uri = uri }
  if client.initialized then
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
  vim.api.nvim_buf_set_extmark(bufnr, loading, 0, 0, {
    virt_text = { { "Horizon: starting the language server…", "Comment" } },
    virt_text_pos = "overlay",
  })
  when_initialized(client, function(ready)
    if not vim.api.nvim_buf_is_loaded(bufnr) then
      came_from[uri] = nil
      return
    end
    if not ready then
      came_from[uri] = nil
      vim.api.nvim_buf_clear_namespace(bufnr, loading, 0, -1)
      fail(uri, "the Horizon language server did not start (its output is in Neovim's LSP log)")
      return
    end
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
  end)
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
      came_from[vim.api.nvim_buf_get_name(args.buf)] = nil
    end,
  })
end

return M
