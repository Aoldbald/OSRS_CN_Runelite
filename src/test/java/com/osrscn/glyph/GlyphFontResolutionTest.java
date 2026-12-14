package com.osrscn.glyph;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import net.runelite.client.util.Filepath;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class GlyphFontResolutionTest
{
	@Rule
	public TemporaryFolder temporary = new TemporaryFolder();

	private Filepath fontDir() throws Exception
	{
		Path dir = temporary.newFolder("font").toPath();
		Files.writeString(dir.resolve("Mine.ttf"), "x");
		Files.writeString(dir.resolve("zz.OTF"), "x");
		Files.writeString(dir.resolve("notes.txt"), "x");
		return Filepath.Unchecked.getRooted(dir);
	}

	@Test
	public void configuredNameInsideTheFontFolderResolves() throws Exception
	{
		Filepath dir = fontDir();
		assertEquals("Mine.ttf", GlyphService.resolveFontFile(dir, "Mine.ttf").getFileName());
	}

	@Test
	public void oldAbsolutePathFallsBackToBundledFont() throws Exception
	{
		Filepath dir = fontDir();
		Path absolute = Filepath.Unchecked.getPath(dir).resolve("Mine.ttf").toAbsolutePath();
		assertNull(GlyphService.resolveFontFile(dir, absolute.toString()));
		assertNull(GlyphService.resolveFontFile(dir, "C:\\Windows\\Fonts\\msyh.ttc"));
		assertNull(GlyphService.resolveFontFile(dir, "../Mine.ttf"));
		assertNull(GlyphService.resolveFontFile(dir, "sub/Mine.ttf"));
	}

	@Test
	public void missingOrBlankNameFallsBackToBundledFont() throws Exception
	{
		Filepath dir = fontDir();
		assertNull(GlyphService.resolveFontFile(dir, "Nope.ttf"));
		assertNull(GlyphService.resolveFontFile(dir, ""));
		assertNull(GlyphService.resolveFontFile(null, "Mine.ttf"));
	}

	@Test
	public void dropInPicksTheFirstFontFileInSortedOrder() throws Exception
	{
		assertEquals("Mine.ttf", GlyphService.externalDropInFont(fontDir()).getFileName());
	}

	@Test
	public void dropInIsNullWhenTheFolderIsMissingOrEmpty() throws Exception
	{
		Path none = temporary.getRoot().toPath().resolve("absent");
		assertNull(GlyphService.externalDropInFont(Filepath.Unchecked.getRooted(none)));
		assertNull(GlyphService.externalDropInFont(Filepath.Unchecked.getRooted(temporary.newFolder("empty").toPath())));
		assertNull(GlyphService.externalDropInFont(null));
	}
}
