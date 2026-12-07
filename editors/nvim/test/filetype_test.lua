-- Filetype detection for `horizon://` file buffers: Neovim's `vim.filetype.match` from the
-- repository path and buffer contents, falling back to the server's `languageId`.
local h = dofile(vim.fs.dirname(debug.getinfo(1, "S").source:sub(2)) .. "/harness.lua")({
  split = false,
}, {
  [".github/workflows/ci.yml"] = { text = "name: CI\non: push\n", languageId = "yml" },
  ["app.yaml"] = { text = "key: value\n", languageId = "yaml" },
  ["README.md"] = { text = "# Horizon\n", languageId = "md" },
  ["Makefile"] = { text = "all:\n\techo ok\n", languageId = "plaintext" },
  ["Dockerfile"] = { text = "FROM alpine:3.20\n", languageId = "plaintext" },
  ["bin/run"] = { text = "#!/usr/bin/env bash\necho hi\n", languageId = "plaintext" },
  ["dir/My%20Config.yml"] = { text = "a: 1\n", languageId = "yml" },
  ["notes.unknownext"] = { text = "object X\n", languageId = "scala" },
  ["bad.unknownext"] = { text = "hello\n", languageId = "../evil" },
})
local R = h.root

local function open_and_wait(path, first_line)
  vim.cmd.edit(R .. path)
  h.settle(function()
    return h.lines()[1] == first_line
  end)
end

open_and_wait(".github/workflows/ci.yml", "name: CI")
h.check(".yml gets yaml even when server sends yml", vim.bo.filetype == "yaml", vim.bo.filetype)

open_and_wait("app.yaml", "key: value")
h.check(".yaml gets yaml", vim.bo.filetype == "yaml", vim.bo.filetype)

open_and_wait("README.md", "# Horizon")
h.check(".md gets markdown even when server sends md", vim.bo.filetype == "markdown", vim.bo.filetype)

open_and_wait("Makefile", "all:")
h.check("Makefile gets make", vim.bo.filetype == "make", vim.bo.filetype)

open_and_wait("Dockerfile", "FROM alpine:3.20")
h.check("Dockerfile gets dockerfile", vim.bo.filetype == "dockerfile", vim.bo.filetype)

open_and_wait("bin/run", "#!/usr/bin/env bash")
h.check("extensionless bash script gets sh from content", vim.bo.filetype == "sh", vim.bo.filetype)
h.check("on_detect sets b:is_bash for bash shebang", vim.b.is_bash == 1, vim.b.is_bash)

open_and_wait("dir/My%20Config.yml", "a: 1")
h.check("percent-encoded path detects yaml", vim.bo.filetype == "yaml", vim.bo.filetype)

open_and_wait("notes.unknownext", "object X")
h.check("unknown extension falls back to safe server languageId", vim.bo.filetype == "scala", vim.bo.filetype)

open_and_wait("bad.unknownext", "hello")
h.check("unsafe server languageId is rejected", vim.bo.filetype == "", vim.bo.filetype)

open_and_wait("src/main/scala/Foo.scala", h.file_text)
h.check(".scala gets scala", vim.bo.filetype == "scala", vim.bo.filetype)

h.finish()
