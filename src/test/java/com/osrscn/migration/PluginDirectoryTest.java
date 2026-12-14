package com.osrscn.migration;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.osrscn.AiBackend;
import com.osrscn.OsrscnConfig;
import com.osrscn.OsrscnPlugin;
import com.osrscn.glyph.GlyphService;
import com.osrscn.translate.AiTranslator;
import com.osrscn.translate.MissingCollector;
import com.osrscn.translate.TranslationStore;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.runelite.client.RuneLite;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class PluginDirectoryTest
{
	private Path legacy;
	private Path target;

	@Before
	public void isolate() throws Exception
	{
		String base = System.getProperty("osrscn.test.fixtureRoot");
		assertNotNull("Test JVM must be isolated", base);
		Path home = Path.of(base).toRealPath();
		assertTrue(RuneLite.RUNELITE_DIR.toPath().toAbsolutePath().startsWith(home));
		legacy = RuneLite.RUNELITE_DIR.toPath().resolve("osrscn");
		target = RuneLite.PLUGIN_DATA.resolve("osrscn");
		deleteTree(legacy);
		deleteTree(target);
	}

	@After
	public void clean() throws IOException
	{
		deleteTree(legacy);
		deleteTree(target);
	}

	@Test
	public void descriptorDeclaresInternalNameAndLegacyDirectory()
	{
		PluginDescriptor d = OsrscnPlugin.class.getAnnotation(PluginDescriptor.class);
		assertEquals("osrscn", d.internalName());
		assertEquals("osrscn", d.legacyDataDirectory());
	}

	@Test
	public void runeLiteMovesTheLegacyFolderOnFirstCall() throws Exception
	{
		Files.createDirectories(legacy.resolve("zh"));
		byte[] table = "english\ttranslation\n".getBytes(StandardCharsets.UTF_8);
		Files.write(legacy.resolve("zh").resolve("t.tsv"), table);
		Files.write(legacy.resolve(".reflow_id"), "abc123".getBytes(StandardCharsets.UTF_8));

		Filepath dir = pluginDirectory();

		assertEquals(target.toAbsolutePath().normalize(), Filepath.Unchecked.getPath(dir));
		assertFalse(Files.exists(legacy));
		assertArrayEquals(table, Files.readAllBytes(target.resolve("zh").resolve("t.tsv")));
		assertEquals("abc123", Files.readString(target.resolve(".reflow_id")));
	}

	@Test
	public void runeLiteSkipsTheMoveWhenTheTargetAlreadyExists() throws Exception
	{
		Files.createDirectories(legacy);
		Files.writeString(legacy.resolve(".reflow_id"), "abc123");
		Files.createDirectories(target);

		pluginDirectory();

		assertTrue("legacy data stays behind when the target pre-exists", Files.exists(legacy.resolve(".reflow_id")));
		assertFalse(Files.exists(target.resolve(".reflow_id")));
	}

	@Test
	public void servicesTouchNothingOnDiskUntilTheDirectoryIsHandedOver() throws Exception
	{
		Files.createDirectories(legacy.resolve("zh"));
		Files.writeString(legacy.resolve(".reflow_id"), "abc123");
		List<String> before = snapshot(RuneLite.RUNELITE_DIR.toPath());

		TranslationStore store = new TranslationStore();
		AiTranslator ai = new AiTranslator();
		MissingCollector collector = new MissingCollector();
		GlyphService glyph = new GlyphService();
		set(ai, "config", config());
		set(collector, "config", config());

		Method load = TranslationStore.class.getDeclaredMethod("load");
		load.setAccessible(true);
		load.invoke(store);
		Method ensure = AiTranslator.class.getDeclaredMethod("ensureLoaded");
		ensure.setAccessible(true);
		ensure.invoke(ai);
		collector.record("This is a missing sentence for the collector.", "dialogue", "", "Man");
		collector.flushPending();
		Field fontDir = GlyphService.class.getDeclaredField("fontDir");
		fontDir.setAccessible(true);
		assertEquals(null, fontDir.get(glyph));

		assertEquals(before, snapshot(RuneLite.RUNELITE_DIR.toPath()));
		assertFalse(Files.exists(target));
		assertFalse(store.isLoaded());
	}

	@Test
	public void servicesWriteOnlyInsideTheHandedOverDirectory() throws Exception
	{
		Path root = Files.createDirectories(target);
		Filepath dir = Filepath.Unchecked.getRooted(root);
		MissingCollector collector = new MissingCollector();
		set(collector, "config", config());
		collector.setDirectory(dir);
		String id = collector.installId();
		assertTrue(Files.exists(root.resolve(".reflow_id")));
		assertEquals(root.resolve("missing_" + id + ".tsv"), Filepath.Unchecked.getPath(collector.missingFile()));

		TranslationStore store = new TranslationStore();
		store.setDirectory(dir);
		Method load = TranslationStore.class.getDeclaredMethod("load");
		load.setAccessible(true);
		load.invoke(store);
		assertTrue(Files.isDirectory(root.resolve("zh")));
		assertTrue(store.isLoaded());
	}

	@Test
	public void shippedCodeAvoidsUncheckedAndDirectFileAccess() throws Exception
	{
		Path src = Path.of("src", "main", "java");
		List<String> offenders = new ArrayList<>();
		try (java.util.stream.Stream<Path> files = Files.walk(src))
		{
			for (Path p : (Iterable<Path>) files.filter(f -> f.toString().endsWith(".java"))::iterator)
			{
				String name = p.getFileName().toString();
				if (p.toString().replace('\\', '/').contains("/debug/") || name.equals("PlayerAutoTranslationStore.java"))
				{
					continue; // dev-only, never part of the Plugin Hub source
				}
				String text = Files.readString(p);
				for (String banned : new String[]{"Filepath.Unchecked", "RUNELITE_DIR", "java.io.File;", "java.io.FileWriter",
					"java.nio.file.Files", "new File("})
				{
					if (text.contains(banned))
					{
						offenders.add(name + ": " + banned);
					}
				}
			}
		}
		assertEquals(Collections.<String>emptyList(), offenders);
	}

	private static Filepath pluginDirectory() throws Exception
	{
		Method m = net.runelite.client.plugins.Plugin.class.getDeclaredMethod("getPluginDirectory");
		m.setAccessible(true);
		return (Filepath) m.invoke(new OsrscnPlugin());
	}

	private static OsrscnConfig config()
	{
		return (OsrscnConfig) Proxy.newProxyInstance(OsrscnConfig.class.getClassLoader(), new Class<?>[]{OsrscnConfig.class},
			(p, m, a) ->
			{
				switch (m.getName())
				{
					case "aiBackend": return AiBackend.OLLAMA;
					case "ollamaModel": return "m";
					case "collectMissing": return true;
					default: return null;
				}
			});
	}

	private static void set(Object o, String field, Object value) throws Exception
	{
		Field f = o.getClass().getDeclaredField(field);
		f.setAccessible(true);
		f.set(o, value);
	}

	private static List<String> snapshot(Path root) throws IOException
	{
		List<String> out = new ArrayList<>();
		if (!Files.exists(root))
		{
			return out;
		}
		Files.walkFileTree(root, new SimpleFileVisitor<Path>()
		{
			@Override
			public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a)
			{
				out.add("d " + root.relativize(d));
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path f, BasicFileAttributes a)
			{
				out.add("f " + root.relativize(f) + " " + a.size());
				return FileVisitResult.CONTINUE;
			}
		});
		Collections.sort(out);
		return out;
	}

	private static void deleteTree(Path p) throws IOException
	{
		if (!Files.exists(p))
		{
			return;
		}
		Files.walkFileTree(p, new SimpleFileVisitor<Path>()
		{
			@Override
			public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException
			{
				Files.delete(f);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException
			{
				Files.delete(d);
				return FileVisitResult.CONTINUE;
			}
		});
	}
}
