-- Horizon for Neovim (ADR 0010): runs `horizon lsp` next to the language's own server and
-- opens the `horizon://owner/name@sha/path` locations it answers with, which name files in
-- other repositories rather than files on disk.
--
--   require("horizon").setup({
--     cmd = { "horizon", "lsp" },          -- add "--url", "https://..." if logged in to several
--     filetypes = { "scala", "java" },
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

local function horizon_client()
  local clients = (vim.lsp.get_clients or vim.lsp.get_active_clients)({ name = "horizon" })
  for _, client in ipairs(clients) do
    if not client:is_stopped() then
      return client
    end
  end
  return nil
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
  return vim.lsp.start({
    name = "horizon",
    cmd = config.cmd,
    root_dir = root,
    workspace_folders = { { uri = vim.uri_from_fname(root), name = vim.fs.basename(root) } },
  }, { bufnr = bufnr })
end

-- Fills a `horizon://` buffer from `horizon/readFile`, read-only, and keeps the Horizon
-- client attached so navigation continues from inside it.
local function read_remote(bufnr, uri)
  local client = horizon_client()
  if not client then
    vim.notify("horizon: no running Horizon language server to read " .. uri, vim.log.levels.ERROR)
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
