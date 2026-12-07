-- Opening a file from the directory tree (or opening a directory) does not block Neovim:
-- the loading mark appears immediately and clears once the server answers, while a direct
-- `:edit` of a file still waits so an LSP jump can position the cursor right away.
local h = dofile(vim.fs.dirname(debug.getinfo(1, "S").source:sub(2)) .. "/harness.lua")({
  split = "left",
  width = 40,
})
local R = h.root
local loading_ns = vim.api.nvim_get_namespaces()["horizon.loading"]

local function loading_text(bufnr)
  local marks = vim.api.nvim_buf_get_extmarks(
    bufnr or 0,
    loading_ns,
    0,
    -1,
    { details = true }
  )
  if #marks == 0 then
    return nil
  end
  local virt = marks[1][4] and marks[1][4].virt_text
  return virt and virt[1] and virt[1][1] or ""
end

-- Start and initialize the server first, then reveal the tree.
vim.cmd.edit(R .. "src/main/scala/Foo.scala")
h.settle(h.file_shown)
h.horizon.reveal()
h.settle(h.cursor_on("Foo%.scala"))

-- `<CR>` on a file in the tree returns immediately with a loading mark, without blocking.
h.cursor_to("Bar%.scala")
local ticked_before_loaded = false
vim.defer_fn(function()
  if not h.file_shown() then
    ticked_before_loaded = true
  end
end, 5)
h.horizon.open_entry()
h.check("open_entry switches to the file immediately", h.name() == R .. "src/main/scala/Bar.scala", h.name())
h.check("open_entry does not block until the file arrives", not h.file_shown(), h.lines())
h.check(
  "a loading mark is shown immediately for the file",
  loading_text() == "Horizon: reading the file…",
  loading_text()
)
h.settle(h.file_shown)
h.check("the event loop ran while the file was loading", ticked_before_loaded)
h.check("the file loads once answered", h.file_shown(), h.lines())
h.check("the loading mark is cleared once the file loads", loading_text() == nil, loading_text())

-- `-` to an unloaded parent directory also returns immediately with a loading mark.
h.horizon.open_parent()
h.check("open_parent switches to the directory immediately", h.name() == R .. "src/main/scala/", h.name())
h.check("open_parent does not block until the listing arrives", (h.lines()[1] or "") == "", h.lines())
h.check(
  "a loading mark is shown immediately for the directory",
  loading_text() == "Horizon: listing the directory…",
  loading_text()
)
h.settle(h.cursor_on("Bar%.scala"))
h.check("the directory loads and puts the cursor on the file", h.cursor_line():match("Bar%.scala"), h.lines())
h.check("the loading mark is cleared once the directory loads", loading_text() == nil, loading_text())

-- Direct `:edit` of a file when the server is running stays synchronous (for LSP jumps).
vim.cmd.wincmd("p")
vim.cmd.edit(R .. "src/test/T.scala")
h.check("direct edit of a file still waits for its lines", h.file_shown(), h.lines())
h.check("no loading mark remains after direct edit", loading_text() == nil, loading_text())

h.finish()
