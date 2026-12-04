"""Bazel rule for building Sphinx HTML documentation."""

def _sphinx_docs_impl(ctx):
    html_dir = ctx.actions.declare_directory(ctx.label.name + "/_build/html")
    doctrees_dir = ctx.actions.declare_directory(ctx.label.name + "/_build/doctrees")

    args = ctx.actions.args()
    args.add("--config", ctx.file.config)
    args.add("--html", html_dir.path)
    args.add("--doctrees", doctrees_dir.path)
    args.add("--release", ctx.attr.release)
    args.add_all(ctx.files.srcs)

    ctx.actions.run(
        inputs = ctx.files.srcs + [ctx.file.config],
        outputs = [html_dir, doctrees_dir],
        executable = ctx.attr.sphinx[DefaultInfo].files_to_run,
        arguments = [args],
        mnemonic = "SphinxBuild",
        progress_message = "Building Sphinx HTML docs for %{label}",
    )

    return [DefaultInfo(files = depset([html_dir]))]

sphinx_docs = rule(
    implementation = _sphinx_docs_impl,
    attrs = {
        "config": attr.label(
            allow_single_file = True,
            mandatory = True,
            doc = "Sphinx configuration file (conf.py)",
        ),
        "release": attr.string(
            doc = "Full project version; sets conf.py's `release`, with `version` as its X.Y prefix",
        ),
        "sphinx": attr.label(
            executable = True,
            cfg = "exec",
            mandatory = True,
            doc = "Sphinx build binary",
        ),
        "srcs": attr.label_list(
            allow_files = True,
            doc = "Source files for the documentation build",
        ),
    },
    doc = "Builds Sphinx HTML documentation into a tree artifact at <name>/_build/html.",
)
