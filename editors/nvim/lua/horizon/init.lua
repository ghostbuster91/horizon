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
-- JVM starting: several seconds on a busy machine. Ctrl-C ends the wait sooner.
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

-- Waits out a client's `initialize`, before which the server refuses `horizon/readFile`.
local function initialized(client)
  vim.wait(START_TIMEOUT_MS, function()
    return client.initialized or client:is_stopped()
  end, 20)
  return client.initialized and not client:is_stopped()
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

-- Fills a `horizon://` buffer from `horizon/readFile`, read-only, and keeps the Horizon
-- client attached so navigation continues from inside it. Attaching is also what runs
-- `on_attach` for the buffer, which has its text and filetype by then.
local function read_remote(bufnr, uri)
  local client = horizon_client() or start_detached(bufnr)
  if not client or not initialized(client) then
    vim.notify(
      "horizon: cannot open " .. uri .. ": the Horizon language server did not start (its output is in Neovim's LSP log)",
      vim.log.levels.ERROR
    )
    return
  end
  -- Method-call syntax from Neovim 0.11 on; the field-call form is gone in later versions.
  local response
  if vim.fn.has("nvim-0.11") == 1 then
    response = client:request_sync("horizon/readFile", { uri = uri }, 10000, bufnr)
  else
    response = client.request_sync("horizon/readFile", { uri = uri }, 10000, bufnr)
  end
  if not response or response.err or not response.result then
    local why = response and response.err and response.err.message or "not found in Horizon"
    vim.notify("horizon: cannot open " .. uri .. ": " .. why, vim.log.levels.ERROR)
    return
  end
  local lines = vim.split(response.result.text, "\n", { plain = true })
  if lines[#lines] == "" then
    table.remove(lines)
  end
  for i, line in ipairs(lines) do
    lines[i] = line:gsub("\r$", "")
  end
  vim.bo[bufnr].buftype = "nofile"
  vim.bo[bufnr].swapfile = false
  vim.bo[bufnr].modifiable = true
  vim.api.nvim_buf_set_lines(bufnr, 0, -1, false, lines)
  vim.bo[bufnr].modified = false
  vim.bo[bufnr].modifiable = false
  vim.bo[bufnr].readonly = true
  local language_id = response.result.languageId
  if type(language_id) == "string" and language_id:match("^[%w_%+%-]+$") then
    vim.bo[bufnr].filetype = language_id
  end
  vim.lsp.buf_attach_client(bufnr, client.id)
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
