package org.frostnova.nova.report.demo;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.bilibili.BilibiliPlatform;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.model.BilibiliLiveMetric;
import org.frostnova.nova.bilibili.model.BilibiliLiveReportOptions;
import org.frostnova.nova.bilibili.model.GuardMedal;
import org.frostnova.nova.bilibili.model.GuardMember;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.model.DanmuRecord;
import org.frostnova.nova.core.model.LiveGap;
import org.frostnova.nova.core.model.LiveStreamerInfo;
import org.frostnova.nova.core.model.TextWithStyle;
import org.frostnova.nova.core.service.live.DefaultLiveDataService;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.service.live.LiveRoomInfoHistory;
import org.frostnova.nova.core.service.push.ReportPaletteSettings;
import org.frostnova.nova.report.factory.NovaCommonPainterFactory;
import org.frostnova.nova.report.painter.BilibiliLiveReportPainter;
import org.frostnova.nova.report.painter.ReportPalette;
import org.frostnova.nova.report.util.FontUtil;
import org.frostnova.nova.report.util.ImageUtil;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.data.util.Pair;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Random;

import static org.mockito.Mockito.mock;

/**
 * README 示意图素材：合成头像／封面，再把合成场次送进报告图插件的真实绘制方法。
 * <p>
 * 固定种子，无网络。人名、房间标题、弹幕一律明显虚构。
 */
public final class DemoAssets {
    static final long SEED = 20_260_910L;

    static final int AVATAR_PX = 256;

    static final int COVER_W = 1280;

    static final int COVER_H = 720;

    static final int REPORT_WIDTH = 1200;

    static final long REPORT_MAX_BYTES = 600 * 1024L;

    static final String MANUAL_FULL_FILE = "09-stream-report.png";

    static final String MANUAL_TOP_FILE = "01-stream-report-top.png";

    /**
     * 开头那一截的高度：截到数据卡第四行露出一角
     */
    static final int MANUAL_TOP_HEIGHT = 1340;

    static final long STREAMER_UID = 100_000_001L;

    static final long STREAMER_B_UID = 100_000_002L;

    static final long STREAMER_C_UID = 100_000_003L;

    static final long ROOM_ID = 900_000_001L;

    static final String STREAMER_A = "示例主播 A";

    static final String STREAMER_B = "示例主播 B";

    static final String STREAMER_C = "示例主播 C";

    static final String ROOM_TITLE = "演示直播间";

    static final String ROOM_TITLE_LATER = "演示直播间（加场）";

    static final String[] VIEWER_NAMES = {"示例观众甲", "示例观众乙", "示例观众丙", "示例观众丁", "示例观众戊"};

    static final long[] VIEWER_UIDS = {
            100_000_011L, 100_000_012L, 100_000_013L, 100_000_014L, 100_000_015L};

    static final String[] AVATAR_FILES = {"avatar-a.png", "avatar-b.png", "avatar-c.png"};

    static final String COVER_FILE = "cover.png";

    static final String ROSTER_FILE = "roster.txt";

    /**
     * 开播时刻写死，词云种子与时长才两次相同。
     * 演示场次离重出那天不能超过 400 天，超了两段缺口一记就被清掉，报告上「采集缺口」那句就没了
     */
    static final long START_MILLIS = 1_792_368_000_000L;

    static final long DURATION_MILLIS = 90L * 60_000L;

    static final String RENDER_VIA = "org.frostnova.nova.report.painter.BilibiliLiveReportPainter.paint";

    /**
     * 词云语料：六十条中性短句，不含真人名
     */
    static final String[] DANMU = {
            "晚上好", "好听", "点歌", "打卡", "第一次来", "收藏了", "签到", "加油", "辛苦了", "休息一下",
            "今天天气不错", "音质很好", "画面清晰", "节奏刚好", "这首喜欢", "再来一遍", "慢慢来", "喝口水",
            "坐下来听", "晚安", "早上好", "下午好", "周末愉快", "周一加油", "学习中", "作业做完了",
            "吃饭去了", "回来了", "路过打卡", "新来的", "老听众", "前排", "后排围观", "安静听",
            "拍手", "鼓掌", "比心", "抱抱", "谢谢分享", "涨知识", "学到了", "记笔记",
            "收藏备用", "反复听", "单曲循环", "下一首也行", "随便听听", "背景音", "专注中", "休息日",
            "加班结束", "通勤路上", "晚饭时间", "宵夜时间", "午休", "课间", "天气凉快", "下雨了",
            "出太阳了", "开窗通风"
    };

    private DemoAssets() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        String mode = args.length == 0 ? "all" : args[0];
        Path root = repoRoot();
        Path demo = root.resolve("docs").resolve("assets").resolve("demo");
        Path report = root.resolve("docs").resolve("assets").resolve("report-demo.png");
        FontUtil fonts = bundledFonts();
        if ("generate".equals(mode) || "all".equals(mode)) {
            Path dir = generate(demo, fonts);
            System.out.println("wrote " + dir);
        }
        if ("render".equals(mode) || "all".equals(mode)) {
            if (!Files.isRegularFile(demo.resolve(COVER_FILE))) {
                generate(demo, fonts);
            }
            Rendered rendered = render(demo, report, fonts);
            System.out.println("rendered-by " + rendered.via());
            System.out.println("png " + rendered.width() + "x" + rendered.height()
                    + " bytes=" + rendered.bytes() + " " + rendered.path());
        }
        // 隐藏金额的那一张只按需单独出：发布流程（render/all）不带走它，docs/assets 不收多余的图
        if ("hidden".equals(mode)) {
            if (!Files.isRegularFile(demo.resolve(COVER_FILE))) {
                generate(demo, fonts);
            }
            HiddenRendered hidden = renderHidden(demo, report.getParent(), fonts);
            System.out.println("hidden-png " + hidden.width() + "x" + hidden.height()
                    + " bytes=" + hidden.bytes() + " " + hidden.path());
            System.out.println("hidden-text-bytes " + hidden.hiddenText().length()
                    + " shown-text-bytes " + hidden.shownText().length());
        }
    }

    static FontUtil bundledFonts() {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getPaint().getFonts().add("内置");
        // 表情字体「内置表情」也进表：缺了它，昵称与弹幕里的表情画成豆腐块
        properties.getPaint().getFonts().add("内置表情");
        FontUtil fonts = new FontUtil(new DefaultResourceLoader(), properties);
        fonts.init();
        return fonts;
    }

    static Path generate(Path dir, FontUtil fonts) throws IOException {
        Files.createDirectories(dir);
        Random rng = new Random(SEED);
        String[] initials = {"A", "B", "C"};
        for (int i = 0; i < AVATAR_FILES.length; i++) {
            writePng(avatar(rng, fonts, initials[i]), dir.resolve(AVATAR_FILES[i]));
        }
        writePng(cover(rng, fonts), dir.resolve(COVER_FILE));
        Files.writeString(dir.resolve(ROSTER_FILE), rosterText(), StandardCharsets.UTF_8);
        return dir;
    }

    static Rendered render(Path demoDir, Path reportPng, FontUtil fonts) throws IOException {
        return render(demoDir, reportPng, fonts, ReportPalette.DEFAULT);
    }

    /**
     * 手册用的两张：整张报告图与它开头那一截，配色取出厂默认。
     * README 的 docs/assets/report-demo.png 不经这里，仍是上面那一版
     */
    static ManualRendered renderManual(Path demoDir, Path imagesDir, FontUtil fonts) throws IOException {
        ReportPalette palette = ReportPalette.preset(ReportPaletteSettings.FACTORY_DEFAULT)
                .orElseThrow(() -> new IOException("factory default palette not found: "
                        + ReportPaletteSettings.FACTORY_DEFAULT))
                .palette();
        Rendered full = render(demoDir, imagesDir.resolve(MANUAL_FULL_FILE), fonts, palette);
        BufferedImage image = ImageIO.read(full.path().toFile());
        int height = Math.min(MANUAL_TOP_HEIGHT, image.getHeight());
        Path top = imagesDir.resolve(MANUAL_TOP_FILE);
        writePng(image.getSubimage(0, 0, image.getWidth(), height), top);
        return new ManualRendered(full, top, image.getWidth(), height);
    }

    static Rendered render(Path demoDir, Path reportPng, FontUtil fonts, ReportPalette palette) throws IOException {
        Files.createDirectories(reportPng.getParent());
        DemoReportPainter painter = demoPainter(demoDir, fonts);
        String version = projectVersion(repoRoot());

        JSONObject params = new JSONObject();
        params.put("box_ranking", 5);
        Optional<String> base64 = painter.paint(
                BilibiliPlatform.BILIBILI.id(),
                new LiveStreamerInfo(STREAMER_UID, STREAMER_A, ROOM_ID, "demo-face-0"),
                BilibiliLiveReportOptions.of(params, true), palette);
        if (base64.isEmpty()) {
            throw new IOException("BilibiliLiveReportPainter.paint returned empty");
        }

        BufferedImage nativeImage = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(base64.get())));
        if (nativeImage == null) {
            throw new IOException("paint bytes were not a PNG");
        }
        // 绘制器画布宽 900。示意图要 1200±100：按宽放大后再收成索引色，
        // 直接 ImageIO 无损 PNG 会超过 600 KB。
        BufferedImage scaled = ImageUtil.resizeByWidth(nativeImage, REPORT_WIDTH);
        BufferedImage compact = indexed(scaled);
        writePng(compact, reportPng);
        long bytes = Files.size(reportPng);
        if (bytes > REPORT_MAX_BYTES) {
            throw new IOException("report PNG " + bytes + " bytes exceeds " + REPORT_MAX_BYTES);
        }
        System.out.println("rendered-by " + RENDER_VIA);
        System.out.println("footer-version " + version);
        return new Rendered(reportPng, compact.getWidth(), compact.getHeight(), bytes, RENDER_VIA, painter);
    }

    /**
     * 隐藏金额的那一张与两版文字报告。同一份演示数据、同一个画手，只是金额不可见——
     * 出图给人对照「露出的东西不增不减」这句话用的，不进 docs/assets
     */
    static HiddenRendered renderHidden(Path demoDir, Path dir, FontUtil fonts) throws IOException {
        Files.createDirectories(dir);
        DemoReportPainter painter = demoPainter(demoDir, fonts);
        LiveStreamerInfo streamer = new LiveStreamerInfo(STREAMER_UID, STREAMER_A, ROOM_ID, "demo-face-0");
        JSONObject params = new JSONObject();
        params.put("box_ranking", 5);
        BilibiliLiveReportOptions shownOptions = BilibiliLiveReportOptions.of(params, true);
        BilibiliLiveReportOptions hiddenOptions = BilibiliLiveReportOptions.of(params, false);

        Optional<String> base64 = painter.paint(BilibiliPlatform.BILIBILI.id(), streamer, hiddenOptions);
        if (base64.isEmpty()) {
            throw new IOException("BilibiliLiveReportPainter.paint returned empty for hidden session");
        }
        BufferedImage nativeImage = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(base64.get())));
        if (nativeImage == null) {
            throw new IOException("paint bytes were not a PNG");
        }
        Path hiddenPng = dir.resolve("report-demo-hidden.png");
        BufferedImage compact = indexed(ImageUtil.resizeByWidth(nativeImage, REPORT_WIDTH));
        writePng(compact, hiddenPng);
        long bytes = Files.size(hiddenPng);
        if (bytes > REPORT_MAX_BYTES) {
            throw new IOException("hidden report PNG " + bytes + " bytes exceeds " + REPORT_MAX_BYTES);
        }

        String shownText = painter.textReport(BilibiliPlatform.BILIBILI.id(), streamer, shownOptions);
        String hiddenText = painter.textReport(BilibiliPlatform.BILIBILI.id(), streamer, hiddenOptions);
        Files.writeString(dir.resolve("report-demo-text-shown.txt"), shownText, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("report-demo-text-hidden.txt"), hiddenText, StandardCharsets.UTF_8);
        return new HiddenRendered(hiddenPng, compact.getWidth(), compact.getHeight(), bytes, shownText, hiddenText);
    }

    /**
     * 组出演示画手：合成头像、封面与夹具数据各就各位，两版出图共用一份
     */
    static DemoReportPainter demoPainter(Path demoDir, FontUtil fonts) throws IOException {
        return demoPainter(demoDir, fonts, null);
    }

    /**
     * 带画坊的那一支：传 null 自建；判据要挂钧子收画上去的字时，把覆写过画字方法的
     * 画坊从这里递进来，出图照常、字被旁路收一份
     */
    static DemoReportPainter demoPainter(Path demoDir, FontUtil fonts, NovaCommonPainterFactory factory) throws IOException {
        BufferedImage[] avatars = new BufferedImage[AVATAR_FILES.length];
        for (int i = 0; i < AVATAR_FILES.length; i++) {
            String name = AVATAR_FILES[i];
            avatars[i] = ImageUtil.readImageFromPath(demoDir.resolve(name).toString())
                    .orElseThrow(() -> new IOException("missing " + name));
        }
        BufferedImage coverRaw = ImageUtil.readImageFromPath(demoDir.resolve(COVER_FILE).toString())
                .orElseThrow(() -> new IOException("missing " + COVER_FILE));

        NovaCoreProperties coreProperties = new NovaCoreProperties();
        coreProperties.getPaint().getFonts().add("内置");
        // 同 bundledFonts()：表情字体进表，表情才画得出来
        coreProperties.getPaint().getFonts().add("内置表情");
        Properties buildInfo = new Properties();
        buildInfo.setProperty("version", projectVersion(repoRoot()));
        buildInfo.setProperty("group", "org.frostnova.nova");
        buildInfo.setProperty("artifact", "nova-core");
        buildInfo.setProperty("name", "NovaBot");
        NovaCommonPainterFactory effective = factory != null ? factory
                : new NovaCommonPainterFactory(new BuildProperties(buildInfo), coreProperties, fonts);

        return new DemoReportPainter(
                effective, mock(BilibiliApiUtil.class), fixtureData(), fonts,
                new NovaBilibiliProperties(), mock(LiveRoomInfoHistory.class),
                coverRaw, avatars);
    }

    static String rosterText() {
        StringBuilder text = new StringBuilder();
        text.append(STREAMER_A).append('\t').append(STREAMER_UID).append('\n');
        text.append(STREAMER_B).append('\t').append(STREAMER_B_UID).append('\n');
        text.append(STREAMER_C).append('\t').append(STREAMER_C_UID).append('\n');
        text.append("房间号\t").append(ROOM_ID).append('\n');
        text.append("标题\t").append(ROOM_TITLE).append('\n');
        text.append("改题\t").append(ROOM_TITLE_LATER).append('\n');
        for (int i = 0; i < VIEWER_NAMES.length; i++) {
            text.append(VIEWER_NAMES[i]).append('\t').append(VIEWER_UIDS[i]).append('\n');
        }
        return text.toString();
    }

    static List<String> fictionalNames() {
        return List.of(STREAMER_A, STREAMER_B, STREAMER_C,
                VIEWER_NAMES[0], VIEWER_NAMES[1], VIEWER_NAMES[2], VIEWER_NAMES[3], VIEWER_NAMES[4],
                ROOM_TITLE, ROOM_TITLE_LATER);
    }

    static List<Long> fictionalUids() {
        return List.of(STREAMER_UID, STREAMER_B_UID, STREAMER_C_UID, ROOM_ID,
                VIEWER_UIDS[0], VIEWER_UIDS[1], VIEWER_UIDS[2], VIEWER_UIDS[3], VIEWER_UIDS[4]);
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(Files.readAllBytes(file));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 页脚跟工程根 pom 里的产品版本走，不写死。
     * 父工程的 version 写在产品构件名之前，从产品构件名往后取。
     */
    static String projectVersion(Path root) throws IOException {
        String xml = Files.readString(root.resolve("pom.xml"), StandardCharsets.UTF_8);
        String marker = "<artifactId>nova-parent</artifactId>";
        int at = xml.indexOf(marker);
        if (at < 0) {
            throw new IOException("pom.xml has no nova-parent");
        }
        int open = xml.indexOf("<version>", at);
        int close = open < 0 ? -1 : xml.indexOf("</version>", open);
        if (open < 0 || close < 0) {
            throw new IOException("pom.xml has no version after nova-parent");
        }
        String version = xml.substring(open + "<version>".length(), close).trim();
        if (version.isEmpty() || version.indexOf('<') >= 0 || version.indexOf('$') >= 0) {
            throw new IOException("pom.xml version is not a literal");
        }
        return version;
    }

    static Path repoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (int i = 0; i < 8 && dir != null; i++) {
            if (Files.isRegularFile(dir.resolve("pom.xml"))
                    && Files.isDirectory(dir.resolve("plugins"))
                    && Files.isDirectory(dir.resolve("docs"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("cannot find repository root from " + System.getProperty("user.dir"));
    }

    private static BufferedImage avatar(Random rng, FontUtil fonts, String initial) {
        int n = AVATAR_PX;
        BufferedImage image = new BufferedImage(n, n, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = image.createGraphics();
        hint(graphics);
        Color from = new Color(40 + rng.nextInt(90), 70 + rng.nextInt(110), 130 + rng.nextInt(90));
        Color to = new Color(170 + rng.nextInt(70), 80 + rng.nextInt(90), 130 + rng.nextInt(90));
        graphics.setPaint(new GradientPaint(0, 0, from, n, n, to));
        graphics.fillOval(4, 4, n - 8, n - 8);
        graphics.setColor(new Color(255, 255, 255, 70));
        int shape = rng.nextInt(3);
        if (shape == 0) {
            Polygon triangle = new Polygon();
            triangle.addPoint(n / 2, 42);
            triangle.addPoint(n - 50, n - 58);
            triangle.addPoint(50, n - 58);
            graphics.fillPolygon(triangle);
        } else if (shape == 1) {
            Polygon diamond = new Polygon();
            diamond.addPoint(n / 2, 38);
            diamond.addPoint(n - 42, n / 2);
            diamond.addPoint(n / 2, n - 38);
            diamond.addPoint(42, n / 2);
            graphics.fillPolygon(diamond);
        } else {
            graphics.fillOval(58, 58, n - 116, n - 116);
        }
        drawCentered(graphics, fonts, initial, n / 2, n / 2, 108, Color.WHITE);
        graphics.dispose();
        return image;
    }

    private static BufferedImage cover(Random rng, FontUtil fonts) {
        BufferedImage image = new BufferedImage(COVER_W, COVER_H, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        hint(graphics);
        Color from = new Color(36 + rng.nextInt(40), 48 + rng.nextInt(50), 92 + rng.nextInt(50));
        Color to = new Color(210 + rng.nextInt(30), 96 + rng.nextInt(50), 140 + rng.nextInt(40));
        graphics.setPaint(new GradientPaint(0, 0, from, COVER_W, COVER_H, to));
        graphics.fillRect(0, 0, COVER_W, COVER_H);
        graphics.setColor(new Color(255, 255, 255, 40));
        for (int i = 0; i < 6; i++) {
            int size = 120 + rng.nextInt(180);
            graphics.fillOval(rng.nextInt(COVER_W) - 40, rng.nextInt(COVER_H) - 40, size, size);
        }
        drawCentered(graphics, fonts, ROOM_TITLE, COVER_W / 2, COVER_H / 2 - 24, 72, Color.WHITE);
        drawCentered(graphics, fonts, STREAMER_A, COVER_W / 2, COVER_H / 2 + 64, 36, new Color(255, 255, 255, 220));
        graphics.dispose();
        return image;
    }

    private static void hint(Graphics2D graphics) {
        graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        graphics.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
    }

    private static void drawCentered(Graphics2D graphics, FontUtil fonts, String text,
                                     int centerX, int centerY, int size, Color color) {
        TextWithStyle spec = new TextWithStyle(text, size, color, Font.BOLD);
        Pair<Integer, Integer> box = fonts.getStringWidthAndHeight(graphics, spec);
        int x = centerX - box.getFirst() / 2;
        int y = centerY + box.getSecond() / 4;
        Font original = graphics.getFont();
        graphics.setColor(color);
        int cursor = x;
        for (int codePoint : text.codePoints().toArray()) {
            Font font = fonts.findFontForCharacter(codePoint).deriveFont(Font.BOLD, (float) size);
            graphics.setFont(font);
            String ch = new String(Character.toChars(codePoint));
            graphics.drawString(ch, cursor, y);
            cursor += graphics.getFontMetrics().stringWidth(ch);
        }
        graphics.setFont(original);
    }

    private static BufferedImage indexed(BufferedImage source) {
        BufferedImage out = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_BYTE_INDEXED);
        Graphics2D graphics = out.createGraphics();
        graphics.setColor(Color.WHITE);
        graphics.fillRect(0, 0, out.getWidth(), out.getHeight());
        graphics.drawImage(source, 0, 0, null);
        graphics.dispose();

        // 默认调色板的 86、230 都是 #666666，腾出重复的一项存透明色，保留其余颜色。
        int transparent = 230;
        IndexColorModel palette = (IndexColorModel) out.getColorModel();
        int[] colors = new int[palette.getMapSize()];
        palette.getRGBs(colors);
        colors[transparent] = 0;
        IndexColorModel withAlpha = new IndexColorModel(8, colors.length, colors, 0,
                true, transparent, out.getRaster().getTransferType());
        for (int y = 0; y < source.getHeight(); y++) {
            for (int x = 0; x < source.getWidth(); x++) {
                if ((source.getRGB(x, y) >>> 24) == 0) {
                    out.getRaster().setSample(x, y, 0, transparent);
                } else if (out.getRaster().getSample(x, y, 0) == transparent) {
                    out.getRaster().setSample(x, y, 0, 86);
                }
            }
        }
        return new BufferedImage(withAlpha, out.getRaster(), false, null);
    }

    private static void writePng(BufferedImage source, Path path) throws IOException {
        BufferedImage toWrite = source;
        if (source.getType() != BufferedImage.TYPE_BYTE_INDEXED
                && source.getType() != BufferedImage.TYPE_INT_RGB) {
            toWrite = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D graphics = toWrite.createGraphics();
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, toWrite.getWidth(), toWrite.getHeight());
            graphics.drawImage(source, 0, 0, null);
            graphics.dispose();
        }
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("png");
        if (!writers.hasNext()) {
            ImageIO.write(toWrite, "png", path.toFile());
            return;
        }
        ImageWriter writer = writers.next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        if (param.canWriteCompressed()) {
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(0.0f);
        }
        try (OutputStream stream = Files.newOutputStream(path);
             ImageOutputStream output = ImageIO.createImageOutputStream(stream)) {
            writer.setOutput(output);
            writer.write(null, new IIOImage(toWrite, null, null), param);
        } finally {
            writer.dispose();
        }
    }

    private static LiveDataService fixtureData() {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setSaveLiveData(false);
        DefaultLiveDataService data = new DefaultLiveDataService(properties);
        String platform = BilibiliPlatform.BILIBILI.id();
        long end = START_MILLIS + DURATION_MILLIS;
        data.setLiveStartTime(platform, STREAMER_UID, START_MILLIS);
        data.setLiveEndTime(platform, STREAMER_UID, end);

        // 采集缺口两个成因各留一段：停机（维护）与本房断线（断流）是两格账，各记各的。
        // 一格里不记第二段——每段都是先记后清，比现在早 400 天以上的一记就清掉，
        // 演示场次一旧，记了也留不下来。这样报告上「采集缺口」那句话两个成因的分栏都看得到
        data.recordDowntime(START_MILLIS + 30 * 60_000L, START_MILLIS + 32 * 60_000L, LiveGap.Reason.MAINTENANCE);
        data.recordRoomOutage(platform, STREAMER_UID, START_MILLIS + 70 * 60_000L,
                START_MILLIS + 71 * 60_000L + 20_000L);

        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.DANMU_COUNT, 1_086);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.GIFT_VALUE, 214.6);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.GIFT_PAID, 214.6);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.FREE_GIFT_COUNT, 328);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.SUPER_CHAT_COUNT, 5);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.SUPER_CHAT_VALUE, 210);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.BOX_COUNT, 31);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.BOX_PROFIT, -18.4);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.CAPTAIN_COUNT, 2);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.COMMANDER_COUNT, 1);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.GOVERNOR_COUNT, 1);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.GUARD_VALUE, 3_272);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.GUARD_OPEN_COUNT, 3);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.GUARD_RENEW_COUNT, 1);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.FOLLOW_COUNT, 47);
        data.incrementLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.SHARE_COUNT, 11);
        data.maxLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.LIKE_TOTAL, 1_864);
        data.maxLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.WATCHED_COUNT, 5_420);
        data.maxLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.ONLINE_RANK_COUNT, 86);
        data.maxLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.ONLINE_COUNT, 742);
        data.setLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.FANS_AT_START, 8_640);
        data.setLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.FANS_MEDAL_AT_START, 2_180);
        data.setLiveMetric(platform, STREAMER_UID, BilibiliLiveMetric.GUARD_AT_START, 22);

        // 礼物四档都有，每档种数 1／2／3／5，个数有多有少：888／66、45／6、5、1／0.5、0.3、0.2、0.1、0
        data.recordLiveGift(platform, STREAMER_UID, 900_001L, "示例甲", 888, 3, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_002L, "示例乙", 66, 9, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_003L, "示例丙", 6, 18, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_004L, "示例丁", 0, 99, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_005L, "示例戊", 45, 21, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_006L, "示例己", 5, 47, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_007L, "示例庚", 1, 26, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_008L, "示例辛", 0.5, 12, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_009L, "示例壬", 0.3, 58, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_010L, "示例癸", 0.2, 25, "");
        data.recordLiveGift(platform, STREAMER_UID, 900_011L, "示例子", 0.1, 7, "");

        double[] danmu = {164, 121, 88, 57, 36};
        double[] gift = {72.4, 48.0, 31.2, 16.8, 8.6};
        double[] superChat = {80, 50, 30, 20, 10};
        int[] superChatCount = {2, 1, 1, 1, 1};
        double[] box = {11, 8, 6, 4, 2};
        double[] boxProfit = {18.6, 4.2, -3.5, -9.8, -16.4};
        // 流水＝礼物＋醒目留言＋上舰金额：观众甲 72.4＋80＋1998（总督）、乙 48＋50＋998（提督）、
        // 丙 31.2＋30＋138（舰长）、丁 16.8＋138（舰长续费）、戊只有礼物
        double[] revenue = {2150.4, 1096.0, 199.2, 154.8, 8.6};
        for (int i = 0; i < VIEWER_UIDS.length; i++) {
            long viewer = VIEWER_UIDS[i];
            data.recordLiveUserName(platform, STREAMER_UID, viewer, VIEWER_NAMES[i]);
            data.recordLiveUserFace(platform, STREAMER_UID, viewer, "demo-face-" + (i % AVATAR_FILES.length));
            data.incrementLiveUserMetric(platform, STREAMER_UID, BilibiliLiveMetric.DANMU_USERS, viewer, danmu[i]);
            data.incrementLiveUserMetric(platform, STREAMER_UID, BilibiliLiveMetric.GIFT_USERS, viewer, gift[i]);
            data.incrementLiveUserMetric(platform, STREAMER_UID, BilibiliLiveMetric.SUPER_CHAT_USERS, viewer, superChat[i]);
            data.incrementLiveUserMetric(platform, STREAMER_UID, BilibiliLiveMetric.SUPER_CHAT_USERS_COUNT, viewer, superChatCount[i]);
            data.incrementLiveUserMetric(platform, STREAMER_UID, BilibiliLiveMetric.BOX_USERS, viewer, box[i]);
            data.incrementLiveUserMetric(platform, STREAMER_UID, BilibiliLiveMetric.BOX_PROFIT_USERS, viewer, boxProfit[i]);
            data.incrementLiveUserMetric(platform, STREAMER_UID, BilibiliLiveMetric.REVENUE_USERS, viewer, revenue[i]);
            if (i < 4) {
                data.incrementLiveUserMetric(platform, STREAMER_UID, BilibiliLiveMetric.GUARD_USERS, viewer, 1);
            }
            data.recordLiveMetricUser(platform, STREAMER_UID, BilibiliLiveMetric.ENTER_USERS, viewer);
            data.recordLiveMetricUser(platform, STREAMER_UID, BilibiliLiveMetric.LIKE_USERS, viewer);
        }

        int minutes = (int) (DURATION_MILLIS / 60_000L);
        for (int minute = 0; minute < minutes; minute++) {
            long at = START_MILLIS + minute * 60_000L;
            double base = 5 + 4 * Math.sin(minute / 8.0);
            double peak = minute > 28 && minute < 38 ? 28 : 0;
            double second = minute > 62 && minute < 70 ? 22 : 0;
            data.incrementLiveSeries(platform, STREAMER_UID, BilibiliLiveMetric.DANMU_COUNT,
                    at, Math.round(base + peak + second));
            if (minute % 5 == 0) {
                data.incrementLiveSeries(platform, STREAMER_UID, BilibiliLiveMetric.GIFT_VALUE, at, 2.8);
            }
            if (minute % 18 == 0) {
                data.incrementLiveSeries(platform, STREAMER_UID, BilibiliLiveMetric.SUPER_CHAT_VALUE, at, 30);
            }
            if (minute % 21 == 0) {
                data.incrementLiveSeries(platform, STREAMER_UID, BilibiliLiveMetric.BOX_COUNT, at, 3);
            }
            if (minute % 37 == 0) {
                data.incrementLiveSeries(platform, STREAMER_UID, BilibiliLiveMetric.GUARD_VALUE, at, 138);
            }
            data.maxLiveSeries(platform, STREAMER_UID, BilibiliLiveMetric.WATCHED_COUNT,
                    at, 640 + minute * 48L);
            double online = 480 + 140 * Math.sin(minute / 10.0);
            if (minute > 28 && minute < 38) {
                online += 220;
            }
            data.maxLiveSeries(platform, STREAMER_UID, BilibiliLiveMetric.ONLINE_COUNT,
                    at, Math.round(online));
        }

        for (int i = 0; i < DANMU.length; i++) {
            int times = 64 - i;
            for (int n = 0; n < times; n++) {
                data.incrementLiveWordFrequency(platform, STREAMER_UID, DANMU[i]);
            }
        }
        return data;
    }

    record Rendered(Path path, int width, int height, long bytes, String via,
                    BilibiliLiveReportPainter painter) {
    }

    /**
     * 隐藏金额那一版出图与两版文字报告
     */
    record HiddenRendered(Path path, int width, int height, long bytes, String shownText, String hiddenText) {
    }

    record ManualRendered(Rendered full, Path top, int topWidth, int topHeight) {
    }

    /**
     * 走正式绘制器，只把「向平台取图」的口子换成本地合成图。
     */
    static final class DemoReportPainter extends BilibiliLiveReportPainter {
        private final BufferedImage coverRaw;

        private final BufferedImage face;

        private final BufferedImage[] rankingFaces;

        DemoReportPainter(NovaCommonPainterFactory factory, BilibiliApiUtil api, LiveDataService liveDataService,
                          FontUtil fontUtil, NovaBilibiliProperties properties, LiveRoomInfoHistory roomInfoHistory,
                          BufferedImage coverRaw, BufferedImage[] avatars) {
            super(factory, api, liveDataService, fontUtil, properties, roomInfoHistory);
            this.coverRaw = coverRaw;
            this.face = ImageUtil.maskToCircle(ImageUtil.resize(avatars[0], AVATAR_SIZE, AVATAR_SIZE));
            this.rankingFaces = new BufferedImage[avatars.length];
            for (int i = 0; i < avatars.length; i++) {
                this.rankingFaces[i] = ImageUtil.maskToCircle(
                        ImageUtil.resize(avatars[i], RANKING_AVATAR_SIZE, RANKING_AVATAR_SIZE));
            }
        }

        @Override
        protected BufferedImage loadCover(LiveStreamerInfo source) {
            BufferedImage scaled = ImageUtil.resizeByWidth(coverRaw, CONTENT_WIDTH);
            if (scaled.getHeight() < COVER_HEIGHT) {
                scaled = ImageUtil.resizeByHeight(coverRaw, COVER_HEIGHT);
            }
            int cropX = Math.max(0, (scaled.getWidth() - CONTENT_WIDTH) / 2);
            int cropY = Math.max(0, (scaled.getHeight() - COVER_HEIGHT) / 2);
            BufferedImage banner = scaled.getSubimage(cropX, cropY,
                    Math.min(CONTENT_WIDTH, scaled.getWidth()), Math.min(COVER_HEIGHT, scaled.getHeight()));
            return ImageUtil.maskToRoundedRectangle(banner, CANVAS_RADIUS - 5);
        }

        @Override
        protected BufferedImage faceImage(LiveStreamerInfo source) {
            return face;
        }

        @Override
        protected BufferedImage avatar(String url) {
            if (url == null || url.isBlank()) {
                return rankingFaces[0];
            }
            int index = Math.floorMod(url.hashCode(), rankingFaces.length);
            return rankingFaces[index];
        }

        @Override
        protected Optional<Long> fansCount(Long uid) {
            return Optional.of(8_688L);
        }

        @Override
        protected Optional<Integer> fansMedalCount(Long uid) {
            return Optional.of(2_204);
        }

        @Override
        protected Optional<Integer> guardCount(Long roomId, Long uid) {
            return Optional.of(27);
        }

        @Override
        protected Optional<List<GuardMember>> guardList(Long roomId, Long uid) {
            return Optional.of(List.of(
                    new GuardMember(VIEWER_UIDS[0], VIEWER_NAMES[0], 1, 2800,
                            demoMedal("示例甲", 30, new Color(255, 196, 64), new Color(255, 140, 40), new Color(180, 90, 0))),
                    new GuardMember(VIEWER_UIDS[1], VIEWER_NAMES[1], 2, 1900,
                            demoMedal("示例乙", 20, new Color(168, 112, 255), new Color(96, 48, 200), new Color(64, 24, 140))),
                    new GuardMember(VIEWER_UIDS[2], VIEWER_NAMES[2], 3, 1100,
                            demoMedal("示例丙", 10, new Color(96, 176, 255), new Color(32, 96, 210), new Color(16, 48, 140))),
                    new GuardMember(VIEWER_UIDS[3], VIEWER_NAMES[3], 3, 800,
                            demoMedal("示例丁", 5, new Color(255, 128, 176), new Color(220, 64, 128), new Color(150, 24, 80))),
                    new GuardMember(VIEWER_UIDS[4], VIEWER_NAMES[4], 3, 500,
                            demoMedal("示例戊", 1, new Color(120, 210, 160), new Color(32, 150, 96), new Color(16, 90, 56)))));
        }

        /**
         * 夹具的醒目留言原文：演示画手不落明细档，名单下半行从这里来
         */
        @Override
        protected List<DanmuRecord> superChatRecords(String platform, Long uid) {
            return List.of(
                    new DanmuRecord(START_MILLIS + 21 * 60_000L,
                            VIEWER_UIDS[0], VIEWER_NAMES[0], "开场那首点得值，祝开播顺利", DanmuRecord.Type.SUPER_CHAT),
                    new DanmuRecord(START_MILLIS + 43 * 60_000L,
                            VIEWER_UIDS[1], VIEWER_NAMES[1], "这段solo太稳了，收下", DanmuRecord.Type.SUPER_CHAT),
                    new DanmuRecord(START_MILLIS + 67 * 60_000L,
                            VIEWER_UIDS[0], VIEWER_NAMES[0], "再来一遍刚才那段", DanmuRecord.Type.SUPER_CHAT));
        }

        private static GuardMedal demoMedal(String name, int level, Color start, Color end, Color border) {
            return new GuardMedal(name, level, true, start, end, border, Color.WHITE, null);
        }
    }
}
