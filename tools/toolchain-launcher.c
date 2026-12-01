/* Android PIE launcher for the packaged development tools. */
#define _GNU_SOURCE
#include <errno.h>
#include <ctype.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static const char *required(const char *name) {
    const char *value = getenv(name);
    if (!value || !*value) {
        fprintf(stderr, "Development tool is unavailable (%s).\n", name);
        exit(127);
    }
    return value;
}

static void set_path(const char *name, const char *root, const char *suffix) {
    char *value = NULL;
    if (asprintf(&value, "%s/%s", root, suffix) < 0 || setenv(name, value, 1) != 0) {
        perror("toolchain environment");
        exit(126);
    }
    free(value);
}

int main(int argc, char **argv) {
    const char *command = strrchr(argv[0], '/');
    command = command ? command + 1 : argv[0];
    const char *root = required("POCKET_TOOLCHAIN_ROOT");
    setenv("PREFIX", root, 1);
    setenv("TERMUX_PREFIX", root, 1);
    const char *libraries = getenv("LD_LIBRARY_PATH");
    char *library_path = NULL;
    if (asprintf(&library_path, "%s/lib%s%s", root, libraries && *libraries ? ":" : "", libraries ? libraries : "") < 0 ||
        setenv("LD_LIBRARY_PATH", library_path, 1) != 0) {
        perror("toolchain libraries");
        return 126;
    }
    free(library_path);

    const char *executable = NULL;
    const char *extra1 = NULL;
    const char *extra2 = NULL;
    if (strcmp(command, "git") == 0) {
        executable = required("POCKET_GIT");
        set_path("GIT_EXEC_PATH", root, "libexec/git-core");
        set_path("GIT_TEMPLATE_DIR", root, "share/git-core/templates");
        setenv("GIT_CONFIG_NOSYSTEM", "1", 1);
        setenv("GIT_PAGER", "cat", 1);
    } else if (strcmp(command, "python") == 0 || strcmp(command, "python3") == 0 || strcmp(command, "pip") == 0 || strcmp(command, "pip3") == 0) {
        executable = required("POCKET_PYTHON");
        setenv("PYTHONHOME", root, 1);
        if (strncmp(command, "pip", 3) == 0) {
            extra1 = "-m";
            extra2 = "pip";
        }
    } else if (strcmp(command, "node") == 0 || strcmp(command, "npm") == 0 || strcmp(command, "npx") == 0) {
        executable = required("POCKET_NODE");
        if (strcmp(command, "npm") == 0) extra1 = required("POCKET_NPM_CLI");
        if (strcmp(command, "npx") == 0) extra1 = required("POCKET_NPX_CLI");
    } else {
        if (!isalnum((unsigned char)command[0])) return 127;
        for (const char *character = command; *character; character++) {
            if (!isalnum((unsigned char)*character) && !strchr("._+-", *character)) return 127;
        }
        char *target = NULL;
        if (asprintf(&target, "%s/exec/%s", root, command) < 0) return 126;
        executable = target;
    }

    char **arguments = calloc((size_t)argc + 3, sizeof(char *));
    if (!arguments) return 126;
    int next = 0;
    arguments[next++] = (char *)command;
    if (extra1) arguments[next++] = (char *)extra1;
    if (extra2) arguments[next++] = (char *)extra2;
    for (int i = 1; i < argc; i++) arguments[next++] = argv[i];
    execv(executable, arguments);
    fprintf(stderr, "%s: %s\n", command, strerror(errno));
    free(arguments);
    return 126;
}
