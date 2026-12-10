-- `find_files` and `:HorizonFiles`: a repository's files by part of their path, into the
-- quickfix list, each entry the `horizon://` file it opens.
local h = dofile(vim.fs.dirname(debug.getinfo(1, "S").source:sub(2)) .. "/harness.lua")({
  split = false,
})
local R = h.root

local function quickfix()
  return vim.fn.getqflist({ title = 1, items = 1 })
end

-- The quickfix entries as `{ buffer name, text }`.
local function entries()
  local found = {}
  for _, item in ipairs(quickfix().items) do
    found[#found + 1] = { vim.api.nvim_buf_get_name(item.bufnr), item.text }
  end
  return found
end

-- The answer to a search for `query` has arrived: the list is titled by it.
local function answered(query)
  return function()
    return quickfix().title == "Horizon files: " .. query
  end
end

-- The messages `vim.notify` gets, at any level, while `action` runs and until one arrives.
local function notified_while(action)
  local messages, notify = {}, vim.notify
  vim.notify = function(message, level)
    messages[#messages + 1] = { message, level }
  end
  action()
  h.settle(function()
    return #messages > 0
  end)
  vim.notify = notify
  return messages
end

-- From Lua, by repository: the default branch, since no revision is named.
h.horizon.find_files("o/r", "SCALA")
h.settle(answered("SCALA"))
h.check("the files found are in the quickfix list, by the URI that opens each", vim.deep_equal(entries(), {
  { R .. "src/main/scala/Bar.scala", "src/main/scala/Bar.scala" },
  { R .. "src/main/scala/Foo.scala", "src/main/scala/Foo.scala" },
  { R .. "src/test/T.scala", "src/test/T.scala" },
}), entries())
h.check("under a title naming the query", quickfix().title == "Horizon files: SCALA", quickfix().title)
h.check("asked of the repository with no revision", vim.deep_equal(h.asked(), { "findFiles o/r SCALA -" }), h.asked())
h.check("the quickfix window is open", vim.bo.buftype == "quickfix", vim.bo.buftype)

-- An entry opens as any `horizon://` location does.
vim.cmd.cclose()
vim.cmd.cfirst()
h.settle(h.file_shown)
h.check("an entry opens its file", h.name() == R .. "src/main/scala/Bar.scala", h.name())
h.check("with its text", h.file_shown(), h.lines())

-- `:HorizonFiles {query}` in a `horizon://` buffer: that buffer's repository, at its commit.
h.reset_asked()
vim.cmd("HorizonFiles build")
h.settle(answered("build"))
h.check("the query alone searches the buffer's repository at its commit", vim.deep_equal(h.asked(), { "findFiles o/r build abc" }), h.asked())
h.check("and lists what it finds", vim.deep_equal(entries(), { { R .. "build.sbt", "build.sbt" } }), entries())
vim.cmd.cclose()

-- `:HorizonFiles {owner/name} {query}`: the repository named, at its default branch.
h.reset_asked()
vim.cmd("HorizonFiles o/r T.scala")
h.settle(answered("T.scala"))
h.check("a repository and a query search that repository", vim.deep_equal(h.asked(), { "findFiles o/r T.scala -" }), h.asked())
h.check("at its default branch", vim.deep_equal(entries(), { { R .. "src/test/T.scala", "src/test/T.scala" } }), entries())
vim.cmd.cclose()

-- More matched than the limit: what there is, and a message saying it is not all.
h.reset_asked()
local cut = notified_while(function()
  h.horizon.find_files("o/r", "scala", { limit = 2 })
end)
h.settle(answered("scala"))
h.check("a list cut short lists up to the limit", #quickfix().items == 2, entries())
h.check("with the limit asked", vim.deep_equal(h.asked(), { "findFiles o/r scala - limit 2" }), h.asked())
h.check(
  "and says more matched",
  #cut == 1 and cut[1][2] == vim.log.levels.INFO and cut[1][1]:match("first 2 files") ~= nil,
  cut
)
vim.cmd.cclose()

-- A count on the command is the limit, and not a line of the buffer: this one has one line.
h.reset_asked()
local counted = notified_while(function()
  vim.cmd("2HorizonFiles o/r scala")
end)
h.check("a count is sent as the limit", vim.deep_equal(h.asked(), { "findFiles o/r scala - limit 2" }), h.asked())
h.check("and cuts the list there", #quickfix().items == 2 and #counted == 1, { entries(), counted })
vim.cmd.cclose()
h.reset_asked()
vim.cmd("200HorizonFiles o/r T.scala")
h.settle(function()
  return #h.asked() > 0
end)
h.check("a count past the buffer's last line too", vim.deep_equal(h.asked(), { "findFiles o/r T.scala - limit 200" }), h.asked())
h.settle(answered("T.scala"))
vim.cmd.cclose()

-- Nothing found: the list is emptied and a message says so, with no quickfix window.
local none = notified_while(function()
  h.horizon.find_files("o/r", "nothing")
end)
h.check("no file found is said, not an error", #none == 1 and none[1][2] == vim.log.levels.INFO, none)
h.check("and empties the list", #quickfix().items == 0, entries())
h.check("without opening it", vim.bo.buftype ~= "quickfix", vim.bo.buftype)

-- A repository Horizon has no snapshot of answers `null`.
local absent = notified_while(function()
  h.horizon.find_files("o/gone", "Foo", { revision = "v9" })
end)
h.check(
  "no snapshot is a warning naming the repository and revision",
  #absent == 1 and absent[1][2] == vim.log.levels.WARN and absent[1][1]:match("o/gone at v9") ~= nil,
  absent
)

-- The query alone outside a `horizon://` buffer has no repository to search.
vim.cmd.enew()
h.reset_asked()
local unnamed = notified_while(function()
  vim.cmd("HorizonFiles Foo")
end)
h.check(
  "the query alone elsewhere asks for the repository",
  #unnamed == 1 and unnamed[1][2] == vim.log.levels.ERROR,
  unnamed
)
h.check("and sends nothing", #h.asked() == 0, h.asked())

h.finish()
