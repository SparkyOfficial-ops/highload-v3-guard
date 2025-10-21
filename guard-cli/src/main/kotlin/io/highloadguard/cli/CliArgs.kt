package io.highloadguard.cli

data class ParsedCli(
    val command: String,
    val positionals: List<String>,
    val options: Map<String, String>,
    val flags: Set<String>,
) {
    fun opt(name: String, envKey: String? = null, default: String? = null): String? {
        options[name]?.let { return it }
        if (envKey != null) {
            System.getenv(envKey)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return default
    }

    fun hasFlag(name: String): Boolean = name in flags
}

object CliArgsParser {
    fun parse(args: Array<String>): ParsedCli {
        if (args.isEmpty()) {
            return ParsedCli("help", emptyList(), emptyMap(), emptySet())
        }
        val command = args[0].lowercase()
        val positionals = mutableListOf<String>()
        val options = LinkedHashMap<String, String>()
        val flags = LinkedHashSet<String>()

        var i = 1
        while (i < args.size) {
            val token = args[i]
            if (token.startsWith("--")) {
                val eq = token.indexOf('=')
                if (eq > 2) {
                    options[token.substring(2, eq)] = token.substring(eq + 1)
                } else {
                    val key = token.substring(2)
                    if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                        options[key] = args[++i]
                    } else {
                        flags.add(key)
                    }
                }
            } else {
                positionals.add(token)
            }
            i++
        }
        return ParsedCli(command, positionals, options, flags)
    }
}
