package com.osrscn.text;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared helpers for the OSRS rich-text tags ({@code <col=RRGGBB>}, {@code </col>}, {@code <br>}, ...).
 * Previously each hook re-implemented these with slightly different regexes.
 */
public final class Tags
{
	// <u=RRGGBB> (coloured underline links, e.g. quest requirements) carry colour just like <col=RRGGBB>.
	private static final Pattern COL = Pattern.compile("<(?:col|u)=([0-9a-fA-F]{6})", Pattern.CASE_INSENSITIVE);
	private static final Pattern COL_TAG = Pattern.compile("</?col[^>]*>", Pattern.CASE_INSENSITIVE);
	private static final Pattern ALL_TAGS = Pattern.compile("<[^>]+>");
	// Opening colour tags only (<col=..>, <colHIGHLIGHT>); </col> has a '/' and is intentionally excluded.
	private static final Pattern OPEN_COL = Pattern.compile("<col[=a-zA-Z0-9]*?>");
	private static final Pattern COL_PLACEHOLDER = Pattern.compile("<colNum\\d+>");
	// Every colour/underline/strikethrough tag + colour placeholder, for stripping a line to plain text.
	private static final Pattern STYLE = Pattern.compile("(?i)</?(?:col|u|str)[^>]*>|<colNum\\d+>");
	private static final Pattern WHITESPACE = Pattern.compile("\\s+");

	// The game stores some colours as named style tokens ("@qj_highlight@Odd Old Man@qj_normal@") that its
	// own client script expands to <col=..> when drawing (cs2 proc 9790). The widget text keeps the token.
	private static final Pattern TOKEN = Pattern.compile("@([a-z][a-z0-9_]*)@");
	private static final Map<String, String> TOKENS = new HashMap<>();

	static
	{
		TOKENS.put("clr_col", "</col>");
		TOKENS.put("clr_u", "</u>");
		TOKENS.put("clr_str", "</str>");
		TOKENS.put("clr_shad", "</shad>");
		TOKENS.put("clr", "</col></u></str></shad>");
		String[][] cols = {
			{"red", "ff0000"}, {"gre", "00ff00"}, {"blu", "0000ff"}, {"yel", "ffff00"}, {"cya", "00ffff"},
			{"mag", "ff00ff"}, {"whi", "ffffff"}, {"bla", "000000"}, {"dre", "800000"}, {"dbl", "000080"},
			{"dma", "800080"}, {"lre", "ff9040"}, {"or1", "ffb000"}, {"or2", "ff7000"}, {"or3", "ff3000"},
			{"or4", "ff981f"}, {"gr1", "c0ff00"}, {"gr2", "80ff00"}, {"gr3", "40ff00"},
			{"qj_normal", "000080"}, {"qj_highlight", "800000"}, {"qj_done", "ff0000"},
			// opaque-chat variants; the client picks other shades when chat is transparent
			{"mes_hl_red", "e00a19"}, {"mes_hl_gre", "06600c"}, {"mes_hl_pur", "6800bf"},
			{"mes_hl_mag", "ef0083"}, {"mes_hl_blu", "0000b2"}, {"mes_hl_cya", "00ffff"},
			{"mes_hl_ora", "b25000"},
		};
		for (String[] c : cols)
		{
			TOKENS.put(c[0], "<col=" + c[1] + ">");
		}
		TOKENS.put("mes_normal", "</col>");
	}

	private Tags()
	{
	}

	/** Replace known {@code @name@} style tokens (e.g. {@code @qj_highlight@}) with the equivalent
	 *  {@code <col=..>}/{@code </col>} tags; unknown {@code @x@} text is left alone. */
	public static String expandTokens(String s)
	{
		if (s == null || s.indexOf('@') < 0)
		{
			return s;
		}
		Matcher m = TOKEN.matcher(s);
		StringBuffer sb = null;
		while (m.find())
		{
			String rep = TOKENS.get(m.group(1));
			if (rep == null)
			{
				continue;
			}
			if (sb == null)
			{
				sb = new StringBuffer(s.length() + 16);
			}
			m.appendReplacement(sb, Matcher.quoteReplacement(rep));
		}
		if (sb == null)
		{
			return s;
		}
		m.appendTail(sb);
		return sb.toString();
	}

	/** First {@code <col=RRGGBB>} colour in the string, or {@code fallback} if there is none. */
	public static int firstColor(String s, int fallback)
	{
		if (s == null)
		{
			return fallback;
		}
		Matcher m = COL.matcher(expandTokens(s));
		return m.find() ? Integer.parseInt(m.group(1), 16) : fallback;
	}

	/** Remove every {@code <col>}/{@code </col>} tag, leaving other tags and the text intact. */
	public static String stripCol(String s)
	{
		return s == null ? "" : COL_TAG.matcher(expandTokens(s)).replaceAll("");
	}

	/** Remove every tag and collapse whitespace; {@code <br>} becomes a space so words stay separated. */
	public static String stripTags(String s)
	{
		if (s == null)
		{
			return "";
		}
		String noTags = ALL_TAGS.matcher(expandTokens(s).replace("<br>", " ").replace('\u00A0', ' ')).replaceAll("");
		return WHITESPACE.matcher(noTags).replaceAll(" ").trim();
	}

	/** Lower-case 6-digit hex of an RGB value, for building {@code <col=RRGGBB>} tags. */
	public static String hex(int rgb)
	{
		return String.format("%06x", rgb & 0xFFFFFF);
	}

	// The <colNumN> colour-placeholder scheme below mirrors RuneLingual (BSD 2-Clause, see NOTICE) so we
	// can reuse its transcript data, whose English keys store colours as <colNum0>, <colNum1>, ... with
	// </col> left literal. We must produce identical keys at lookup time or coloured text never matches.

	/** Opening colour tags ({@code <col=..>}, {@code <colHIGHLIGHT>}) in order; {@code </col>} is excluded. */
	public static List<String> colorTags(String s)
	{
		List<String> out = new ArrayList<>();
		if (s != null)
		{
			Matcher m = OPEN_COL.matcher(expandTokens(s));
			while (m.find())
			{
				out.add(m.group());
			}
		}
		return out;
	}

	/** Replace opening colour tags with {@code <colNum0>}, {@code <colNum1>}, ... (transcript data format). */
	public static String placeholdColors(String s)
	{
		if (s == null)
		{
			return "";
		}
		// OPEN_COL can only match text starting with a literal lower-case "<col" (it is case-sensitive,
		// and "</col>" does not contain that substring), so anything else is returned unchanged - skip
		// the split + StringBuilder allocation. This runs several times per widget per lookup.
		s = expandTokens(s);
		if (s.indexOf("<col") < 0)
		{
			return s;
		}
		String[] parts = OPEN_COL.split(s);
		StringBuilder sb = new StringBuilder(s.length());
		for (int i = 0; i < parts.length; i++)
		{
			sb.append(parts[i]);
			if (i < parts.length - 1)
			{
				sb.append("<colNum").append(i).append('>');
			}
		}
		return sb.toString();
	}

	/** Inverse of {@link #placeholdColors}: substitute the captured tags back in by index. */
	public static String restoreColors(String s, List<String> tags)
	{
		if (s == null)
		{
			return "";
		}
		for (int i = 0; i < tags.size(); i++)
		{
			s = s.replace("<colNum" + i + ">", tags.get(i));
		}
		return s;
	}

	/** How many {@code <colNumN>} placeholders a string carries, to check a translation kept them all. */
	public static int placeholderCount(String s)
	{
		if (s == null)
		{
			return 0;
		}
		int n = 0;
		Matcher m = COL_PLACEHOLDER.matcher(s);
		while (m.find())
		{
			n++;
		}
		return n;
	}

	/** Drop colour placeholders and any literal {@code </col>}, for single-colour glyph rendering. */
	public static String stripColorPlaceholders(String s)
	{
		if (s == null)
		{
			return "";
		}
		return COL_TAG.matcher(COL_PLACEHOLDER.matcher(s).replaceAll("")).replaceAll("");
	}

	/** Drop every colour/underline/strikethrough tag and colour placeholder, leaving plain text, so a
	 *  styled line ({@code <u=ff0000>Temple of Ikov</u>}, struck {@code <str>...}) can match a plain
	 *  transcript key (quest/diary names are stored without styling). */
	public static String stripStyle(String s)
	{
		return s == null ? "" : STYLE.matcher(expandTokens(s)).replaceAll("");
	}
}
