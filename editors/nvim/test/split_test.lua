-- The tree in a window of its own (`tree = { split = "left" }`, the default): which window
-- `reveal`, `open_parent` and `open_entry` use.
local h = dofile(vim.fs.dirname(debug.getinfo(1, "S").source:sub(2)) .. "/harness.lua")({
  split = "left",
  width = 40,
})
local R = h.root

local function windows()
  return vim.api.nvim_tabpage_list_wins(0)
end

local function tree_window()
  for _, win in ipairs(windows()) do
    if vim.w[win].horizon_tree then
      return win
    end
  end
  return nil
end

-- `_` from a file: the tree is split off on the left, the file stays where it was.
vim.cmd.edit(R .. "src/main/scala/Foo.scala")
h.settle(h.file_shown)
local main = vim.api.nvim_get_current_win()
h.horizon.reveal()
h.settle(h.cursor_on("Foo%.scala"))
local tree = tree_window()
h.check("a tree window is split off", tree ~= nil and #windows() == 2, #windows())
h.check("the cursor is in it", vim.api.nvim_get_current_win() == tree)
h.check("on the left", tree and vim.api.nvim_win_get_position(tree)[2] == 0)
h.check("40 columns wide", tree and vim.api.nvim_win_get_width(tree) == 40)
h.check("without line numbers", tree and vim.wo[tree].number == false)
h.check("showing the root", h.name() == R, h.name())
h.check("with the cursor on the file", h.cursor_line():match("Foo%.scala"), h.cursor_line())
h.check("the file is still in its window", h.name(main) == R .. "src/main/scala/Foo.scala")

-- `<CR>` on a file in the tree: it opens in the window beside it, and the tree stays.
h.cursor_to("Bar%.scala")
h.horizon.open_entry()
h.settle(h.file_shown)
h.check("the file opens in the other window", vim.api.nvim_get_current_win() == main)
h.check("which shows it", h.name(main) == R .. "src/main/scala/Bar.scala", h.name(main))
h.check("the tree stays", #windows() == 2 and h.name(tree) == R)

-- `-` from a file: into the tree window there is.
h.horizon.open_parent()
h.settle(h.cursor_on("Bar%.scala"))
h.check("- uses the tree window", vim.api.nvim_get_current_win() == tree and #windows() == 2)
h.check("for the file's directory", h.name() == R .. "src/main/scala/", h.name())
h.check("with the cursor on the file", h.cursor_line():match("Bar%.scala"), h.cursor_line())

-- `-` in the tree window: stays in it.
h.horizon.open_parent()
h.settle(function()
  return h.name() == R .. "src/main/"
end)
h.check("- in the tree stays there", vim.api.nvim_get_current_win() == tree, h.name())
h.check("for the parent", h.name() == R .. "src/main/", h.name())

-- `_` when the tree window shows the root already: it is moved in, not read again.
vim.cmd.wincmd("p")
h.check("back in the file's window", vim.api.nvim_get_current_win() == main)
h.horizon.reveal()
h.settle(function()
  return h.name() == R and h.cursor_on("Bar%.scala")()
end)
vim.api.nvim_win_set_cursor(0, { 1, 0 })
vim.cmd.wincmd("p")
h.reset_asked()
h.horizon.reveal()
h.settle(h.cursor_on("Bar%.scala"))
h.check(
  "the cursor goes back to the file",
  vim.api.nvim_get_current_win() == tree and h.cursor_line():match("Bar%.scala"),
  h.cursor_line()
)
h.check("the root is not read again", #h.asked() == 0, h.asked())

-- Only the tree left: `<CR>` on a file splits a window off for it.
vim.api.nvim_win_close(main, true)
h.check("the tree is alone", #windows() == 1)
h.cursor_to("Foo%.scala")
h.horizon.open_entry()
h.settle(h.file_shown)
local split_off = vim.api.nvim_get_current_win()
h.check("a window is split off", #windows() == 2 and split_off ~= tree)
h.check(
  "which is not a tree window",
  not vim.w[split_off].horizon_tree and vim.wo[split_off].winfixwidth == false
)
h.check("on the tree's right", vim.api.nvim_win_get_position(split_off)[2] > 0)
h.check("the tree keeps its width", vim.api.nvim_win_get_width(tree) == 40)

-- A directory opened by hand outside the tree window keeps its files in its own window.
vim.cmd.edit(R .. "src/test/")
h.settle(h.cursor_on("T%.scala"))
h.horizon.open_entry()
h.settle(h.file_shown)
h.check(
  "the file opens in place",
  vim.api.nvim_get_current_win() == split_off and #windows() == 2,
  h.name()
)

h.finish()
