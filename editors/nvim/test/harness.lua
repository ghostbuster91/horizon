-- What the suites share: the plugin set up against a fake Horizon server running inside
-- Neovim, and a few assertions. The plugin is what is under test, so the server is a
-- stand-in; the server's side of `horizon/listFiles` and `horizon/readFile` is tested over
-- the real protocol in `LspServerSuite`.
--
--   local h = dofile(vim.fs.dirname(debug.getinfo(1, "S").source:sub(2)) .. "/harness.lua")({
--     split = false,  -- the plugin's `tree` option
--   })

-- One repository at one commit, by directory path: each entry a name and whether it is a
-- directory. Every file reads as `object Foo`.
local ROOT = "horizon://o/r@abc/"
local DIRECTORIES = {
  [""] = { { "src", true }, { "build.sbt", false } },
  ["src/"] = { { "main", true }, { "test", true } },
  ["src/main/"] = { { "scala", true } },
  ["src/main/scala/"] = { { "Bar.scala", false }, { "Foo.scala", false } },
  ["src/test/"] = { { "T.scala", false } },
}
local FILE_TEXT = "object Foo"

-- How long the fake takes to answer, so every answer arrives after the request returns,
-- as a real server's does.
local ANSWER_DELAY_MS = 30

return function(tree, files)
  local h = { root = ROOT, file_text = FILE_TEXT }
  files = files or {}

  -- The listings asked for, in order: `listFiles <directory>` and `listAncestors <uri>`,
  -- each relative to the root, and `findFiles <repository> <query> <revision or ->`, with
  -- ` limit <n>` when one was asked.
  local asked = {}

  function h.asked()
    return asked
  end

  function h.reset_asked()
    asked = {}
  end

  local function entries_of(path)
    local entries = {}
    for _, entry in ipairs(DIRECTORIES[path] or {}) do
      local name, is_directory = entry[1], entry[2]
      entries[#entries + 1] = {
        name = name,
        isDirectory = is_directory,
        uri = ROOT .. path .. name .. (is_directory and "/" or ""),
      }
    end
    return entries
  end

  local function listing(uri)
    local path = uri:sub(#ROOT + 1)
    asked[#asked + 1] = "listFiles " .. path
    if not DIRECTORIES[path] then
      return nil, { code = -32602, message = "no such directory" }
    end
    return { entries = entries_of(path) }, nil
  end

  -- Every directory above `uri`, the root first, as Horizon lists them: a directory nothing
  -- is indexed in has no entries.
  local function ancestors(uri)
    local path = uri:sub(#ROOT + 1)
    asked[#asked + 1] = "listAncestors " .. path
    local directories, above = {}, ""
    for segment in path:gsub("/$", ""):gmatch("[^/]+/") do
      directories[#directories + 1] = { uri = ROOT .. above, entries = entries_of(above) }
      above = above .. segment
    end
    if path:gsub("/$", "") ~= "" then
      directories[#directories + 1] = { uri = ROOT .. above, entries = entries_of(above) }
    end
    return { directories = directories }, nil
  end

  -- The files of `o/r` whose path contains the query, in path order and up to `limit`, at
  -- the revision asked or else at the root's commit; `null` for any other repository.
  local function found(params)
    asked[#asked + 1] = ("findFiles %s %s %s"):format(
      params.repository,
      params.query,
      params.revision or "-"
    ) .. (params.limit and (" limit " .. params.limit) or "")
    if params.repository ~= "o/r" then
      return vim.NIL, nil
    end
    local paths = {}
    for directory, entries in pairs(DIRECTORIES) do
      for _, entry in ipairs(entries) do
        local path = directory .. entry[1]
        if not entry[2] and path:lower():find(params.query:lower(), 1, true) then
          paths[#paths + 1] = path
        end
      end
    end
    table.sort(paths)
    local found_files = {}
    for index, path in ipairs(paths) do
      if index <= (params.limit or 50) then
        found_files[#found_files + 1] = { uri = ROOT .. path, path = path }
      end
    end
    return { commit = "abc", files = found_files, truncated = #paths > #found_files }, nil
  end

  -- A server for `vim.lsp.start`'s `cmd` as a function: an RPC client of Neovim's own.
  local next_id = 0
  local function fake_server(_)
    local closing = false
    return {
      request = function(method, params, callback)
        next_id = next_id + 1
        local result, err
        if method == "initialize" then
          result = { capabilities = {} }
        elseif method == "horizon/listFiles" then
          result, err = listing(params.uri)
        elseif method == "horizon/listAncestors" then
          result, err = ancestors(params.uri)
        elseif method == "horizon/readFile" then
          local path = params.uri:sub(#ROOT + 1)
          local file = files[path]
          result = file or { text = FILE_TEXT .. "\n", languageId = "scala" }
        elseif method == "horizon/findFiles" then
          result, err = found(params)
        elseif method == "shutdown" then
          result = vim.NIL
        end
        vim.defer_fn(function()
          callback(err, result)
        end, ANSWER_DELAY_MS)
        return true, next_id
      end,
      notify = function()
        return true
      end,
      is_closing = function()
        return closing
      end,
      terminate = function()
        closing = true
      end,
    }
  end

  h.horizon = require("horizon")
  function h.setup(opts)
    h.horizon.setup(vim.tbl_extend("force", { cmd = fake_server, tree = tree }, opts or {}))
  end
  h.setup()

  local failures = 0

  -- Not `print`, which in `nvim -l` ends its last line without a newline.
  local function say(line)
    io.stdout:write(line, "\n")
  end

  function h.check(name, ok, detail)
    if ok then
      say("ok   " .. name)
    else
      failures = failures + 1
      say("FAIL " .. name .. (detail ~= nil and (": " .. vim.inspect(detail)) or ""))
    end
  end

  function h.lines()
    return vim.api.nvim_buf_get_lines(0, 0, -1, false)
  end

  function h.cursor_line()
    return vim.api.nvim_get_current_line()
  end

  -- The current buffer's name, or the one a window shows.
  function h.name(win)
    return vim.api.nvim_buf_get_name(vim.api.nvim_win_get_buf(win or 0))
  end

  -- Waits for an answer to arrive: until `done()`, or a few seconds. A check after it says
  -- whether it did.
  function h.settle(done)
    vim.wait(3000, done, 10)
  end

  function h.file_shown()
    return h.lines()[1] == FILE_TEXT
  end

  function h.cursor_on(pattern)
    return function()
      return h.cursor_line():match(pattern) ~= nil
    end
  end

  -- Puts the cursor on the first line matching a pattern.
  function h.cursor_to(pattern)
    for row, line in ipairs(h.lines()) do
      if line:match(pattern) then
        vim.api.nvim_win_set_cursor(0, { row, 0 })
        return
      end
    end
    error("no line matches " .. pattern)
  end

  -- The messages `vim.notify` gets at error level while `action` runs and until `done()`.
  function h.errors_while(action, done)
    local errors, notify = {}, vim.notify
    vim.notify = function(message, level)
      if level == vim.log.levels.ERROR then
        errors[#errors + 1] = message
      end
    end
    local ok, err = pcall(function()
      action()
      h.settle(function()
        return #errors > 0 or (done and done())
      end)
    end)
    vim.notify = notify
    if not ok then
      error(err)
    end
    return errors
  end

  -- Ends the suite, with Neovim's exit status saying whether every check passed.
  function h.finish()
    say(failures == 0 and "passed" or (failures .. " failed"))
    vim.cmd(failures == 0 and "qall!" or "cquit!")
  end

  return h
end
