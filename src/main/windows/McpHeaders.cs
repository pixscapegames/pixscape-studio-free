using System;
using System.IO;
using System.Text;
using System.Security.Cryptography;
using System.Text.RegularExpressions;

// Built with the Windows .NET Framework compiler and shipped as a windowless resource.
internal static class McpHeaders {
    static int Main(string[] args) {
        try {
            if (args.Length == 2 && args[0] == "session" && Console.IsInputRedirected) {
                string exe = args[1];
                string token = Console.In.ReadLine();
                if (!Path.IsPathRooted(exe) || !Path.GetFileName(exe).Equals("codex.exe", StringComparison.OrdinalIgnoreCase)
                        || !Regex.IsMatch(token, @"\A[A-Za-z0-9_-]{43}\z")) {
                    return 1;
                }
                var start = new System.Diagnostics.ProcessStartInfo(exe);
                start.UseShellExecute = false;
                start.WorkingDirectory = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
                start.EnvironmentVariables["PIXSCAPE_CODEX_SESSION"] = token;
                using (var child = System.Diagnostics.Process.Start(start)) {
                    return child == null ? 1 : 0;
                }
            }
            if (args.Length != 5 || !Regex.IsMatch(args[1], @"\A(codex|claude|other)\z")
                    || !Regex.IsMatch(args[2], @"\A[a-f0-9]{32}\z")
                    || !Regex.IsMatch(args[4], @"\Apixscape(-[0-9]{1,4})?\z")) {
                return 1;
            }
            int port = int.Parse(args[3]);
            if (port < 1024 || port > 65535) {
                return 1;
            }
            string root = AppDomain.CurrentDomain.BaseDirectory;
            string client = args[1];
            byte[] entropy = Encoding.UTF8.GetBytes(root + "|" + string.Join("|", args, 1, 4));
            if (args[0] == "seal") {
                var input = Convert.FromBase64String(Console.In.ReadToEnd());
                var encrypted = ProtectedData.Protect(input, entropy, DataProtectionScope.CurrentUser);
                Console.Write(Convert.ToBase64String(encrypted));
                return 0;
            }
            if (args[0] != "headers" && args[0] != "open") {
                return 1;
            }
            string file = Path.Combine(root, client + "-" + args[2] + ".dpapi");
            if ((File.GetAttributes(file) & FileAttributes.ReparsePoint) != 0 || new FileInfo(file).Length > 65536) {
                return 1;
            }
            byte[] clear = ProtectedData.Unprotect(File.ReadAllBytes(file), entropy, DataProtectionScope.CurrentUser);
            string[] parts = Encoding.UTF8.GetString(clear).Split(new char[]{'\n'}, 3);
            if (parts.Length != 3 || !Regex.IsMatch(parts[0], @"\A[A-Za-z0-9_-]{43}\z")) {
                return 1;
            }
            if (args[0] == "open") {
                if (Console.IsInputRedirected && Console.In.ReadLine() == "studio") {
                    Console.Write(parts[0]);
                    return 0;
                }
                return 1;
            }
            string home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            string url = "http://127.0.0.1:" + port + "/mcp";
            if (client == "claude") {
                string config = Environment.GetEnvironmentVariable("CLAUDE_CONFIG_DIR");
                string target = String.IsNullOrEmpty(config) ? Path.Combine(home, ".claude.json") : Path.Combine(config, ".claude.json");
                if (!SamePath(target, parts[1]) || Environment.GetEnvironmentVariable("CLAUDE_CODE_MCP_SERVER_NAME") != args[4]
                        || Environment.GetEnvironmentVariable("CLAUDE_CODE_MCP_SERVER_URL") != url) {
                    return 1;
                }
            } else if (client == "codex") {
                string dir = Environment.GetEnvironmentVariable("CODEX_HOME");
                // Codex can filter CODEX_HOME from the helper environment. Use the protected association.
                string target = String.IsNullOrEmpty(dir) ? parts[1] : Path.Combine(dir, "config.toml");
                if (!SamePath(target, parts[1]) || parts[2].Length == 0 || new FileInfo(target).Length > 4194304) {
                    return 1;
                }
                string text = File.ReadAllText(target);
                string block = parts[2];
                int offset = text.IndexOf(block, StringComparison.Ordinal);
                if (offset < 0 || (offset > 0 && text[offset - 1] != '\n')
                        || text.LastIndexOf(block, StringComparison.Ordinal) != offset) {
                    return 1;
                }
            } else {
                return 1;
            }
            Console.Write("{\"Authorization\":\"Bearer " + parts[0] + "\"}");
            return 0;
        } catch {
            return 1;
        }
    }

    private static bool SamePath(string path, string expected) {
        for (var dir = new FileInfo(path).Directory; dir != null; dir = dir.Parent) {
            if ((dir.Attributes & FileAttributes.ReparsePoint) != 0) {
                return false;
            }
        }
        return Path.IsPathRooted(path) && String.Equals(Path.GetFullPath(path), expected, StringComparison.OrdinalIgnoreCase)
            && File.Exists(path) && (File.GetAttributes(path) & FileAttributes.ReparsePoint) == 0;
    }
}
