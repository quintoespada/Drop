using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using Drop.Core;

namespace Drop.Windows;

public sealed class DropSettings
{
    public string Name { get; set; } = "Мой ПК";
    public string AccentId { get; set; } = AccentPalette.DefaultId;
    public string DownloadDirectory { get; set; } = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "Drop");
    public HashSet<string> Trusted { get; set; } = new(StringComparer.Ordinal);
}

internal static class SettingsStore
{
    public static readonly string DirectoryPath = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Drop");
    private static string FilePath => Path.Combine(DirectoryPath, "settings.json");

    public static DropSettings Read()
    {
        try
        {
            if (File.Exists(FilePath) && new FileInfo(FilePath).Length <= 262144)
            {
                var settings = JsonSerializer.Deserialize<DropSettings>(File.ReadAllBytes(FilePath));
                if (settings is not null && settings.Name is not null && !string.IsNullOrWhiteSpace(settings.DownloadDirectory) &&
                    Path.IsPathFullyQualified(settings.DownloadDirectory))
                {
                    TransferEngine.ValidateDeviceName(settings.Name);
                    settings.AccentId = AccentPalette.Get(settings.AccentId).Id;
                    settings.Trusted = new HashSet<string>((settings.Trusted ?? []).Where(v =>
                        v is not null && v.Length == 64 && v.All(Uri.IsHexDigit)).Select(v => v.ToLowerInvariant()), StringComparer.Ordinal);
                    return settings;
                }
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or JsonException or InvalidDataException) { }
        return new DropSettings();
    }

    public static void Save(DropSettings settings)
    {
        Directory.CreateDirectory(DirectoryPath);
        string temporary = FilePath + "." + Guid.NewGuid().ToString("N");
        try
        {
            File.WriteAllBytes(temporary, JsonSerializer.SerializeToUtf8Bytes(settings));
            File.Move(temporary, FilePath, true);
        }
        finally { File.Delete(temporary); }
    }
}
