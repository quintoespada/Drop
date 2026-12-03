using System;
using System.Collections.Generic;
using System.Linq;
using System.Windows;
using System.Windows.Media;

namespace Drop.Windows;

internal sealed record AccentChoice(string Id, string Label, string Hex, Color Color);

internal static class AccentPalette
{
    internal const string DefaultId = "mint";
    internal static IReadOnlyList<AccentChoice> All { get; } = Array.AsReadOnly(new[]
    {
        Choice(DefaultId, "Мята",   0x73E6BD),
        Choice("cyan",    "Циан",   0x7ADDFC),
        Choice("lilac",   "Сирень", 0xBDACFF),
        Choice("amber",   "Янтарь", 0xF4C978),
        Choice("rose",    "Роза",   0xFF9FB5)
    });

    internal static AccentChoice Get(string? id) =>
        All.FirstOrDefault(color => string.Equals(color.Id, id, StringComparison.OrdinalIgnoreCase)) ?? All[0];

    internal static void Apply(string? id)
    {
        var accent = Get(id).Color;
        var graphite = Color.FromRgb(27, 34, 36);
        static byte Mix(byte basis, byte highlight) => (byte)Math.Round(basis * .78 + highlight * .22);
        var tint = Color.FromRgb(Mix(graphite.R, accent.R), Mix(graphite.G, accent.G), Mix(graphite.B, accent.B));
        var resources = Application.Current.Resources;
        resources["AccentBrush"] = Brush(accent);
        resources["AccentTintBrush"] = Brush(tint);
    }

    internal static Brush Brush(Color color)
    {
        var brush = new SolidColorBrush(color);
        brush.Freeze();
        return brush;
    }

    private static AccentChoice Choice(string id, string label, int rgb) =>
        new(id, label, $"#{rgb:X6}", Color.FromRgb((byte)(rgb >> 16), (byte)(rgb >> 8), (byte)rgb));
}
