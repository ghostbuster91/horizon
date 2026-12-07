-- Tree icons: auto-detection of `mini.icons` and `nvim-web-devicons`, `icons = false`,
-- and a custom `icons = function(entry)` provider.
local h = dofile(vim.fs.dirname(debug.getinfo(1, "S").source:sub(2)) .. "/harness.lua")({
  split = false,
})
local R = h.root
local listing_ns = vim.api.nvim_create_namespace("horizon.listing")

-- Returns inline icon extmarks in the current buffer, keyed by 1-based line number:
-- `{ col = byte_col, text = icon_glyph, hl = hl_group_or_nil }`.
local function icon_marks()
  local by_row = {}
  for _, mark in ipairs(vim.api.nvim_buf_get_extmarks(0, listing_ns, 0, -1, { details = true })) do
    local row, col, details = mark[2] + 1, mark[3], mark[4]
    if details.virt_text_pos == "inline" and details.virt_text then
      by_row[row] = {
        col = col,
        text = details.virt_text[1][1],
        hl = details.virt_text[1][2],
        space = details.virt_text[2] and details.virt_text[2][1] or nil,
        hl_mode = details.hl_mode,
      }
    end
  end
  return by_row
end

-- Re-renders the root tree by collapsing `src/`, running optional `before_expand`, then
-- expanding `src/` again so the caller sees only the final full render's calls.
local function rerender(before_expand)
  vim.api.nvim_win_set_cursor(0, { 1, 0 })
  h.horizon.open_entry()
  if before_expand then
    before_expand()
  end
  h.horizon.open_entry()
end

-- 1. With no icon plugin installed: no inline icon extmarks, plain tree lines as before.
vim.cmd.edit(R .. "src/main/scala/Foo.scala")
h.settle(h.file_shown)
h.horizon.reveal()
h.settle(h.cursor_on("Foo%.scala"))
h.check("no icon plugin produces no icon extmarks", vim.tbl_count(icon_marks()) == 0, icon_marks())

-- 2. With `mini.icons` set up (`_G.MiniIcons`): both directories and files get icons,
--    and `mini.icons.get` receives the repo-relative path without trailing slash.
local mini_calls = {}
local fake_mini = {
  get = function(category, name)
    mini_calls[#mini_calls + 1] = { category, name }
    if category == "directory" then
      return "D", "MiniIconsAzure", false
    end
    return "F", "MiniIconsRed", false
  end,
}
package.loaded["mini.icons"] = fake_mini
_G.MiniIcons = fake_mini

rerender(function()
  mini_calls = {}
end)
local marks = icon_marks()
h.check("mini.icons draws icons on all 7 rows", vim.tbl_count(marks) == 7, marks)
h.check("directory gets mini.icons directory icon at label col", marks[1] and marks[1].text == "D" and marks[1].hl == "MiniIconsAzure" and marks[1].col == #"▾ ", marks[1])
h.check("nested file gets mini.icons file icon at label col", marks[5] and marks[5].text == "F" and marks[5].hl == "MiniIconsRed" and marks[5].col == #"        ", marks[5])
h.check("icon extmark appends a trailing space and combines hl", marks[5] and marks[5].space == " " and marks[5].hl_mode == "combine", marks[5])
h.check("buffer text stays free of icon glyphs", h.lines()[5] == "        Foo.scala", h.lines()[5])
h.check("mini.icons receives repo-relative path for directory without slash", vim.deep_equal(mini_calls[2], { "directory", "src/main" }), mini_calls)
h.check("mini.icons receives repo-relative path for file", vim.deep_equal(mini_calls[5], { "file", "src/main/scala/Foo.scala" }), mini_calls)

-- 3. Unconfigured `mini.icons` (module present without `_G.MiniIcons`) falls through to
--    `nvim-web-devicons`: files get icons, directories do not.
_G.MiniIcons = nil
local devicon_calls = {}
package.loaded["nvim-web-devicons"] = {
  get_icon = function(name, ext, opts)
    devicon_calls[#devicon_calls + 1] = { name = name, ext = ext, opts = opts }
    if name:match("%.scala$") then
      return "S", "DevIconScala"
    end
    return "X", "DevIconDefault"
  end,
}

rerender(function()
  devicon_calls = {}
end)
marks = icon_marks()
h.check("unconfigured mini.icons falls back to nvim-web-devicons", vim.tbl_count(marks) == 3, marks)
h.check("directories get no icon from nvim-web-devicons", marks[1] == nil and marks[2] == nil and marks[3] == nil and marks[6] == nil, marks)
h.check("files get nvim-web-devicons icon and hl", marks[5] and marks[5].text == "S" and marks[5].hl == "DevIconScala", marks[5])
h.check("build.sbt gets fallback icon", marks[7] and marks[7].text == "X" and marks[7].hl == "DevIconDefault", marks[7])
h.check("devicons.get_icon is called with basename, nil ext, default=true", vim.deep_equal(devicon_calls[2], { name = "Foo.scala", ext = nil, opts = { default = true } }), devicon_calls)

-- 4. `icons = false` disables icons even when providers are loaded.
_G.MiniIcons = fake_mini
h.setup({ tree = { split = false, icons = false } })
rerender()
h.check("icons = false produces no icon extmarks", vim.tbl_count(icon_marks()) == 0, icon_marks())

-- 5. Custom `icons = function(entry)` receives entry fields (including `expanded`),
--    normalizes trailing spaces, skips empty/nil results, and tolerates errors.
local seen = {}
h.setup({
  tree = {
    split = false,
    icons = function(entry)
      seen[entry.path] = entry
      if entry.name == "build.sbt" then
        error("boom")
      end
      if entry.name == "Bar.scala" then
        return nil
      end
      if entry.directory then
        return entry.expanded and "O " or "C", "CustomDir"
      end
      return "I"
    end,
  },
})
rerender(function()
  seen = {}
end)
marks = icon_marks()
h.check("expanded directory gets open icon with trailing space normalized", marks[1] and marks[1].text == "O" and marks[1].space == " " and marks[1].hl == "CustomDir", marks[1])
h.check("collapsed directory gets closed icon", marks[6] and marks[6].text == "C" and marks[6].hl == "CustomDir", marks[6])
h.check("nil return skips icon", marks[4] == nil, marks[4])
h.check("custom icon without hl works", marks[5] and marks[5].text == "I" and marks[5].hl == nil, marks[5])
h.check("error in custom provider does not break rendering", marks[7] == nil and #h.lines() == 7, { marks[7], #h.lines() })
h.check("entry exposes uri, name, path, directory, expanded", seen["src/main/scala/Foo.scala"] and seen["src/main/scala/Foo.scala"].name == "Foo.scala" and seen["src/main/scala/Foo.scala"].directory == false and seen["src/main/scala/Foo.scala"].expanded == false, seen["src/main/scala/Foo.scala"])

-- Clean up globals/package mocks before exit.
_G.MiniIcons = nil
package.loaded["mini.icons"] = nil
package.loaded["nvim-web-devicons"] = nil

h.finish()
