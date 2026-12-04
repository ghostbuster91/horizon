-- Horizon for Neovim (ADR 0010): runs `horizon lsp` next to the language's own server and
-- opens the `horizon://owner/name@sha/path` locations it answers with, which name files in
-- other repositories rather than files on disk.
--
--   require("horizon").setup({
--     cmd = { "horizon", "lsp" },          -- add "--url", "https://..." if logged in to several
--     filetypes = { "scala", "java" },
--     on_attach = function(client, bufnr) end,  -- your buffer-local mappings, as for any server
--   })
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

-- A client with no workspace, for reading a `horizon://` document when no client runs:
-- that takes no checkout, as in `nvim horizon://owner/name@sha/path` from any directory.
-- `read_remote` attaches it once the buffer has its text. Neovim 0.10 has no `attach` and
-- attaches now, which only opens the document on the server before its text is there.
local function start_detached(bufnr)
  local id = launch(
    { name = "horizon", cmd = config.cmd, on_attach = config.on_attach },
    { bufnr = bufnr, attach = false }
  )
  return id and vim.lsp.get_client_by_id(id) or nil
end

-- Marks a `horizon://` buffer that is waiting for its server, without touching its text.
local loading = vim.api.nvim_create_namespace("horizon.loading")

local function fail(uri, why)
  vim.notify("horizon: cannot open " .. uri .. ": " .. why, vim.log.levels.ERROR)
end

-- Puts a `horizon/readFile` answer in the buffer, read-only, and keeps the Horizon client
-- attached so navigation continues from inside it. Attaching is also what runs `on_attach`
-- for the buffer, which has its text and filetype by then.
local function answered(bufnr, uri, client, err, file)
  if not vim.api.nvim_buf_is_loaded(bufnr) then
    return
  end
  vim.api.nvim_buf_clear_namespace(bufnr, loading, 0, -1)
  if err or type(file) ~= "table" then
    fail(uri, err and err.message or "not found in Horizon")
    return
  end
  local lines = vim.split(file.text, "\n", { plain = true })
  if lines[#lines] == "" then
    table.remove(lines)
  end
  for i, line in ipairs(lines) do
    lines[i] = line:gsub("\r$", "")
  end
  vim.bo[bufnr].modifiable = true
  vim.api.nvim_buf_set_lines(bufnr, 0, -1, false, lines)
  vim.bo[bufnr].modified = false
  vim.bo[bufnr].modifiable = false
  vim.bo[bufnr].readonly = true
  local language_id = file.languageId
  if type(language_id) == "string" and language_id:match("^[%w_%+%-]+$") then
    vim.bo[bufnr].filetype = language_id
  end
  vim.lsp.buf_attach_client(bufnr, client.id)
end

-- Method-call syntax from Neovim 0.11 on; the field-call form is gone in later versions.
local METHOD_CALLS = vim.fn.has("nvim-0.11") == 1

-- Reads a `horizon://` buffer from the Horizon server, starting one if none runs.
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
    fail(uri, "the Horizon language server could not be started")
    return
  end
  local params = { uri = uri }
  if client.initialized then
    local response
    if METHOD_CALLS then
      response = client:request_sync("horizon/readFile", params, 10000, bufnr)
    else
      response = client.request_sync("horizon/readFile", params, 10000, bufnr)
    end
    answered(bufnr, uri, client, response and response.err, response and response.result)
    return
  end
  vim.api.nvim_buf_set_extmark(bufnr, loading, 0, 0, {
    virt_text = { { "Horizon: starting the language server…", "Comment" } },
    virt_text_pos = "overlay",
  })
  when_initialized(client, function(ready)
    if not vim.api.nvim_buf_is_loaded(bufnr) then
      return
    end
    if not ready then
      vim.api.nvim_buf_clear_namespace(bufnr, loading, 0, -1)
      fail(uri, "the Horizon language server did not start (its output is in Neovim's LSP log)")
      return
    end
    local function handler(err, file)
      answered(bufnr, uri, client, err, file)
    end
    if METHOD_CALLS then
      client:request("horizon/readFile", params, handler, bufnr)
    else
      client.request("horizon/readFile", params, handler, bufnr)
    end
  end)
end

function M.setup(opts)
  config = vim.tbl_deep_extend("force", vim.deepcopy(defaults), opts or {})
  local group = vim.api.nvim_create_augroup("horizon", { clear = true })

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
end

return M
