-- Browsing a repository as a tree in the current window (`tree = { split = false }`):
-- `reveal`, and what it shares with `open_parent` and `open_entry`.
local h = dofile(vim.fs.dirname(debug.getinfo(1, "S").source:sub(2)) .. "/harness.lua")({
  split = false,
})
local R = h.root

-- From a file, while the server is still starting: the file, then the root, fill in late.
vim.cmd.edit(R .. "src/main/scala/Foo.scala")
h.settle(h.file_shown)
h.check("the file is read", h.file_shown(), h.lines())
h.check("_ is mapped in a file", vim.fn.maparg("_", "n") ~= "")
h.reset_asked()
h.horizon.reveal()
h.settle(h.cursor_on("Foo%.scala"))
h.check("reveal opens the root", h.name() == R, h.name())
h.check("the cursor is on the file", h.cursor_line():match("Foo%.scala"), h.cursor_line())
h.check("every directory down to the file is expanded", vim.deep_equal(h.lines(), {
  "▾ src/",
  "  ▾ main/",
  "    ▾ scala/",
  "        Bar.scala",
  "        Foo.scala",
  "  ▸ test/",
  "  build.sbt",
}), h.lines())
h.check(
  "one request for every directory, the root's own listing among them",
  vim.deep_equal(h.asked(), { "listAncestors src/main/scala/Foo.scala" }),
  h.asked()
)

-- The root already loaded and collapsed: expanded again from the listings it has.
vim.api.nvim_win_set_cursor(0, { 1, 0 })
h.horizon.open_entry()
h.check("src/ collapses", #h.lines() == 2, h.lines())
vim.cmd.edit(R .. "src/main/scala/Bar.scala")
h.settle(h.file_shown)
h.reset_asked()
h.horizon.reveal()
h.settle(h.cursor_on("Bar%.scala"))
h.check("the cursor is on the other file", h.cursor_line():match("Bar%.scala"), h.cursor_line())
h.check("nothing is asked again", #h.asked() == 0, h.asked())

-- From a directory buffer: that directory is shown as it was, the cursor on the same entry.
vim.cmd.edit(R .. "src/test/")
h.settle(h.cursor_on("T%.scala"))
h.check("the directory is read", (h.lines()[1] or ""):match("T%.scala"), h.lines())
h.reset_asked()
h.horizon.reveal()
h.settle(function()
  return h.name() == R and h.cursor_on("T%.scala")()
end)
h.check("reveal opens the root from a directory", h.name() == R, h.name())
h.check("the cursor is on the entry it was on", h.cursor_line():match("T%.scala"), h.lines())
h.check("the directory is expanded", vim.tbl_contains(h.lines(), "  ▾ test/"), h.lines())
h.check("the root's tree had the way down: nothing asked", #h.asked() == 0, h.asked())

-- A file in a directory the server does not know: stops where it could, and says so.
vim.cmd.edit(R .. "src/gone/X.scala")
h.settle(h.file_shown)
h.reset_asked()
local errors = h.errors_while(h.horizon.reveal)
h.check("the missing directory is reported", #errors == 1 and errors[1]:match("src/gone/"), errors)
h.check("the cursor is on the deepest directory reached", h.cursor_line():match("src/"), h.cursor_line())
h.check("src/'s listing says so already: nothing asked", #h.asked() == 0, h.asked())

-- From the root itself: nothing to do.
h.horizon.reveal()
h.check("the root stays", h.name() == R, h.name())

-- The root not loaded and the server starting again: finished once the listing arrives.
vim.cmd.edit(R .. "src/main/scala/Foo.scala")
h.settle(h.file_shown)
vim.cmd.bwipeout({ R, bang = true })
for _, client in ipairs(vim.lsp.get_clients({ name = "horizon" })) do
  client:stop(true)
end
h.settle(function()
  return #vim.lsp.get_clients({ name = "horizon" }) == 0
end)
h.reset_asked()
h.horizon.reveal()
h.check("the root is empty while the server starts", (h.lines()[1] or "") == "", h.lines())
h.settle(h.cursor_on("Foo%.scala"))
h.check("then the cursor is on the file", h.cursor_line():match("Foo%.scala"), h.lines())
h.check(
  "the root is drawn from the same one request",
  vim.deep_equal(h.asked(), { "listAncestors src/main/scala/Foo.scala" }),
  h.asked()
)

-- `_` twice before the first answer, the root not loaded: the second reveal finishes it.
vim.cmd.edit(R .. "src/main/scala/Bar.scala")
h.settle(h.file_shown)
local file = vim.api.nvim_get_current_buf()
vim.cmd.bwipeout({ R, bang = true })
h.reset_asked()
h.horizon.reveal()
vim.cmd.buffer(file)
h.horizon.reveal()
h.check("both asked", #h.asked() == 2, h.asked())
h.settle(h.cursor_on("Bar%.scala"))
h.check("the root is drawn", h.name() == R and #h.lines() > 1, h.lines())
h.check("the cursor is on the file", h.cursor_line():match("Bar%.scala"), h.lines())
h.check("and the root never read on its own", not vim.tbl_contains(h.asked(), "listFiles "), h.asked())

h.finish()
