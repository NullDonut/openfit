package com.openfit.app.protocol;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

/**
 * Builds a ZhBracelet "DIY" dial for the ColorFit Ultra Buzz from a bundled raw template plus a
 * photo. The watch accepts a whole {@code AF AF AF 02} dial and shows whatever images it contains,
 * so a DIY face is made by overwriting the template's background image with the user's photo and
 * re-wrapping the result. The dial's own clock/date layers are left untouched.
 *
 * <p><b>Where the background lives.</b> The template is the raw (uncompressed) dial that
 * {@code LzoUtils.mergeDialFile} wraps into a container. Its images are a packed atlas; the
 * full-screen backdrop is a {@value #BACKGROUND_WIDTH}&times;{@value #BACKGROUND_HEIGHT} image of
 * little-endian RGB565 starting at {@code 0x01cbe8}. The two big-endian {@code u16} fields at
 * {@code 0x82}/{@code 0x84} in the raw header are {@code 320}/{@code 385}, matching this region
 * exactly (320 * 385 * 2 = {@value #BACKGROUND_BYTES} bytes).
 *
 * <p><b>Container format</b> (everything little-endian), byte-for-byte the layout
 * {@code LzoUtils.mergeDialFile} emits:
 *
 * <pre>
 *  0   4 B   magic AF AF AF 02
 *  4   4 B   raw length (LE32)
 *  8   4 B   CRC of the raw dial (the watch does not check it; 0 is accepted)
 * 12   4 B   total stored block length (LE32)
 * 16   4 B   CRC of the stored blocks (not checked; 0 is accepted)
 * 20   4 B   0
 * 24   2 B   block count (LE16)
 * 26   2*n B one LE16 per block: bit15 set = LZO, clear = stored uncompressed
 * 26+2n  N B stored block data, concatenated
 * </pre>
 *
 * <p><b>The face id.</b> The first {@value #DIAL_ID_BYTES} bytes of the raw dial are printable
 * ASCII and are the id the watch reports in its face list and keys an installed dial by ({@code
 * 00050201050040000000} in the template). The watch rejects an upload whose id is already
 * installed, so a DIY build must carry a fresh one; {@link #newDialId} keeps the template's
 * device/face-type prefix and replaces the trailing number. The vendor gives every DIY creation its
 * own id for the same reason.
 *
 * <p>The template is split into {@value #BLOCK_BYTES}-byte blocks and each block is compressed with
 * {@link Lzo1x} (LZO1X-1), then marked with bit15 so the watch inflates it. The vendor's own dials
 * compress every block; the watch's installer was observed to inflate unconditionally, so this
 * builder never emits a stored (bit15 clear) block even when a block would not shrink.
 *
 * <p>Android-free, so the block maths, the RGB565 conversion and the container wrapper can be unit
 * tested on the JVM.
 */
public final class WatchFaceBuilder {
    /** Byte offset of the full-screen background image inside the raw dial. */
    public static final int BACKGROUND_OFFSET = 0x01cbe8;
    /** Background image width in pixels. */
    public static final int BACKGROUND_WIDTH = 320;
    /** Background image height in pixels. */
    public static final int BACKGROUND_HEIGHT = 385;
    /** Background image size in bytes (RGB565, two bytes per pixel). */
    public static final int BACKGROUND_BYTES = BACKGROUND_WIDTH * BACKGROUND_HEIGHT * 2;
    /** Raw dial is cut into blocks of this size before wrapping. */
    public static final int BLOCK_BYTES = 4096;
    /** The face id is the 20 ASCII bytes at the start of the raw dial. */
    public static final int DIAL_ID_BYTES = 20;
    /** Header CRC modes for {@link #wrap(byte[], int)}. */
    public static final int CRC_VENDOR = 0;
    public static final int CRC_ZERO = 1;
    public static final int CRC_IEEE = 2;
    /** Counts DIY ids made in this process so two builds in the same millisecond still differ. */
    private static final AtomicInteger DIAL_ID_SEQ = new AtomicInteger();

    /**
     * Custom 256-entry CRC32 table recovered from NoiseFit's {@code LzoCrcUtils.getCrcTable32()}.
     * The watch's dial installer validates offsets 8 and 16 against this table rather than
     * standard IEEE CRC32 or zero.
     */
    private static final long[] DIAL_CRC_TABLE = {
        1615151721L, 1186549704L, 3897229116L, 2437668236L, 3575590607L, 1886181906L, 1900795753L, 4098871561L,
        1974169757L, 958588230L, 2575554029L, 3771617949L, 3580748672L, 3694713694L, 1662478301L, 457827557L,
        3870987191L, 2963135019L, 2478044409L, 2900136861L, 2676905177L, 990153219L, 3419046402L, 3307485715L,
        623318543L, 3614721833L, 2331755413L, 2928013718L, 494151368L, 1025940958L, 3319369849L, 803999316L,
        2080738846L, 4263245546L, 2605329119L, 1479047010L, 2935278131L, 2647107576L, 2999922017L, 1966906953L,
        1411748149L, 3340230423L, 1989273731L, 3966261817L, 4074581376L, 1705824216L, 3831605302L, 1782359828L,
        652781636L, 327111990L, 3512682440L, 1731850944L, 1374007646L, 908890328L, 2569597458L, 1223585911L,
        3551461474L, 3413625834L, 3208458244L, 3785384131L, 3536924322L, 610734351L, 3713191480L, 2769165111L,
        540521717L, 2595926657L, 1938532971L, 3958779636L, 2363602919L, 2667433378L, 1498201691L, 336544994L,
        958357006L, 1425853394L, 2553728603L, 589157506L, 893729024L, 626205916L, 372834284L, 461819294L,
        4226535950L, 2624764003L, 4241363972L, 3662497732L, 1697458050L, 2825607111L, 2469864203L, 746635318L,
        2287488413L, 2780790933L, 509209437L, 3220480502L, 3576915584L, 459700923L, 4261427995L, 1272706512L,
        1184183626L, 1186729382L, 586686421L, 3704118413L, 3310955078L, 553796546L, 4174258250L, 1436740827L,
        808362987L, 584832512L, 1700307582L, 540800245L, 1760340196L, 1223162650L, 2434716503L, 3664403389L,
        4021510003L, 723924002L, 634252741L, 462922073L, 1910941840L, 2354552572L, 4245108385L, 2154345067L,
        2407141880L, 1794052843L, 3958999888L, 2935350101L, 2144961929L, 1649005597L, 1565579339L, 2466959156L,
        4239356348L, 4220168934L, 928020413L, 4021946758L, 2865728838L, 2146371947L, 2388280546L, 2327386616L,
        3303609299L, 1568428218L, 3416395488L, 2900196861L, 2027746117L, 4237580166L, 2336945061L, 3777684378L,
        3833111860L, 3727220002L, 579331838L, 2775695170L, 3424162465L, 1860539243L, 3735246059L, 1149486466L,
        3597004956L, 2129859827L, 858622420L, 954733868L, 4192330472L, 1376556107L, 3051107806L, 1838735073L,
        689453498L, 3051072176L, 3234720110L, 1058437337L, 2336847205L, 1845131637L, 4239891376L, 1769441682L,
        394543888L, 2554788839L, 2975170458L, 958683795L, 1969241929L, 1543871190L, 368462196L, 3523402659L,
        2009425124L, 1172308400L, 3162961384L, 3628444653L, 2159705445L, 4133233706L, 1641008776L, 1760871057L,
        2792260104L, 3667983608L, 3574678816L, 2768794223L, 3095662429L, 1946062361L, 3335471017L, 3436431652L,
        3946118318L, 1576621561L, 4119774122L, 355228228L, 2253452542L, 3414012115L, 350875648L, 1010525652L,
        668733847L, 1408701766L, 1604902562L, 2417877622L, 3021528228L, 4175056445L, 840759036L, 1612248028L,
        4118426431L, 1431985376L, 964302630L, 358739876L, 1484217416L, 3305509766L, 3326391865L, 2418680770L,
        1358875525L, 2062597922L, 2397140779L, 4003788856L, 3439733401L, 3823925406L, 2060484990L, 836140273L,
        2494273237L, 466191524L, 3144261599L, 1479675548L, 4129170644L, 3919945646L, 2590769776L, 2369340851L,
        2871245592L, 3005826919L, 3495199415L, 2468255218L, 2954410756L, 1342037823L, 2915631804L, 302974167L,
        897550671L, 1502195761L, 710727238L, 2258210957L, 4130036818L, 2329016059L, 4232962278L, 838175687L,
        2361575348L, 3690078925L, 377099141L, 1475320052L, 2353779246L, 1147836896L, 2451021480L, 860575240L
    };

    private WatchFaceBuilder() {}

    /**
     * Overwrites the template's background with {@code argb} and wraps it as an installable dial
     * container. {@code argb} must hold exactly width*height pixels of a
     * {@value #BACKGROUND_WIDTH}&times;{@value #BACKGROUND_HEIGHT} image (row-major, as returned by
     * {@code Bitmap.getPixels}). The template is not modified.
     */
    public static byte[] build(byte[] template, int[] argb, int width, int height) {
        return build(template, argb, width, height, null);
    }

    /**
     * As {@link #build(byte[], int[], int, int)}, but first writes {@code dialId} into the raw dial's
     * id field. A {@code null} id leaves the template's own id in place.
     */
    public static byte[] build(byte[] template, int[] argb, int width, int height, String dialId) {
        return build(template, argb, width, height, dialId, CRC_VENDOR);
    }

    /**
     * As {@link #build(byte[], int[], int, int, String)}, selecting the header CRC mode.
     */
    public static byte[] build(byte[] template, int[] argb, int width, int height,
                               String dialId, int crcMode) {
        if (template == null || template.length < BACKGROUND_OFFSET + BACKGROUND_BYTES) {
            throw new IllegalArgumentException("the dial template is missing or truncated");
        }
        if (argb == null || width <= 0 || height <= 0 || argb.length < width * height) {
            throw new IllegalArgumentException("the photo has no pixels");
        }
        if (width != BACKGROUND_WIDTH || height != BACKGROUND_HEIGHT) {
            throw new IllegalArgumentException(
                    "the photo must be scaled to " + BACKGROUND_WIDTH + "x" + BACKGROUND_HEIGHT);
        }
        byte[] raw = template.clone();
        writeBackground(raw, argb, width, height);
        if (dialId != null) {
            writeDialId(raw, dialId);
        }
        ensureCompressibleBackground(raw);
        return wrap(raw, crcMode);
    }

    /**
     * Reads the {@value #DIAL_ID_BYTES}-byte ASCII face id at the start of a raw dial. This is the id
     * the watch reports in its face list and keys an installed dial by.
     */
    public static String readDialId(byte[] raw) {
        if (raw == null || raw.length < DIAL_ID_BYTES) {
            throw new IllegalArgumentException("the dial is too short to hold an id");
        }
        char[] id = new char[DIAL_ID_BYTES];
        for (int i = 0; i < DIAL_ID_BYTES; i++) {
            int c = raw[i] & 0xff;
            if (c < 0x20 || c > 0x7e) {
                throw new IllegalArgumentException("the dial id is not printable ASCII");
            }
            id[i] = (char) c;
        }
        return new String(id);
    }

    /** Writes a {@value #DIAL_ID_BYTES}-character printable-ASCII face id into a raw dial. */
    public static void writeDialId(byte[] raw, String dialId) {
        if (raw == null || raw.length < DIAL_ID_BYTES) {
            throw new IllegalArgumentException("the dial is too short to hold an id");
        }
        if (dialId == null || dialId.length() != DIAL_ID_BYTES) {
            throw new IllegalArgumentException(
                    "the dial id must be exactly " + DIAL_ID_BYTES + " characters");
        }
        byte[] bytes = new byte[DIAL_ID_BYTES];
        for (int i = 0; i < DIAL_ID_BYTES; i++) {
            char c = dialId.charAt(i);
            if (c < 0x20 || c > 0x7e) {
                throw new IllegalArgumentException("the dial id must be printable ASCII");
            }
            bytes[i] = (byte) c;
        }
        System.arraycopy(bytes, 0, raw, 0, DIAL_ID_BYTES);
    }

    /**
     * A fresh face id for a DIY build: the template's own device/face-type prefix followed by a
     * six-digit non-zero number unique to this process and moment. The vendor gives every DIY
     * creation its own id; reusing the template's would collide with the face already installed
     * under that id and the watch would reject the upload as a duplicate.
     */
    public static String newDialId(byte[] template) {
        String base = readDialId(template);
        int fixed = Math.min(base.length(), DIAL_ID_BYTES - 6);
        long value = nextDialNumber();
        String tail = Long.toString(value);
        StringBuilder id = new StringBuilder(DIAL_ID_BYTES);
        id.append(base, 0, fixed);
        for (int i = tail.length(); i < DIAL_ID_BYTES - fixed; i++) {
            id.append('0');
        }
        id.append(tail);
        return id.toString();
    }

    /** Six non-zero decimal digits that are very unlikely to repeat within or between builds. */
    private static long nextDialNumber() {
        long mixed = System.currentTimeMillis() * 31
                + DIAL_ID_SEQ.getAndIncrement() * 0x9E3779B9L
                + ThreadLocalRandom.current().nextLong();
        return 1L + Math.floorMod(mixed, 999_999L);
    }

    /** Writes {@code argb} into the raw dial's background region as little-endian RGB565. */
    public static void writeBackground(byte[] raw, int[] argb, int width, int height) {
        int at = BACKGROUND_OFFSET;
        int pixels = width * height;
        for (int i = 0; i < pixels; i++) {
            int c = argb[i];
            int v = (((c >> 16) & 0xff) >> 3) << 11
                    | (((c >> 8) & 0xff) >> 2) << 5
                    | ((c & 0xff) >> 3);
            raw[at++] = (byte) v;
            raw[at++] = (byte) (v >> 8);
        }
    }

    /**
     * Wraps a raw dial into the {@code AF AF AF 02} container, compressing every
     * {@value #BLOCK_BYTES}-byte block with LZO1X-1. The result is what
     * {@link BuzzUpload#isDialContainer} expects and what the Buzz uploader streams as-is.
     *
     * <p>The build runs the compressor twice — once to size the output exactly and once to fill it —
     * so it needs no large scratch buffer. That is cheap (the whole dial is under 0.5 MB) and keeps
     * peak memory low on weak phones.
     */
    public static byte[] wrap(byte[] raw) {
        return wrap(raw, CRC_VENDOR);
    }

    /** Wraps a raw dial using the selected header CRC mode ({@link #CRC_VENDOR}, {@link #CRC_ZERO}, or {@link #CRC_IEEE}). */
    public static byte[] wrap(byte[] raw, int crcMode) {
        if (raw == null || raw.length == 0) {
            throw new IllegalArgumentException("the dial is empty");
        }
        int blocks = (raw.length + BLOCK_BYTES - 1) / BLOCK_BYTES;
        int header = BuzzUpload.DIAL_HEADER_BYTES + 2 * blocks;
        int[] lengths = new int[blocks];
        int[] dict = Lzo1x.newDictionary();
        byte[] scratch = new byte[Lzo1x.maxCompressedLength(BLOCK_BYTES)];

        long storedTotal = 0;
        for (int i = 0; i < blocks; i++) {
            int off = i * BLOCK_BYTES;
            int length = Math.min(BLOCK_BYTES, raw.length - off);
            int compressed = Lzo1x.compress(raw, off, length, scratch, 0, dict);
            if (compressed >= 0x8000) {
                throw new IllegalStateException("a dial block compressed past the 15-bit size field");
            }
            lengths[i] = compressed;
            storedTotal += compressed;
        }
        if (storedTotal > Integer.MAX_VALUE - header) {
            throw new IllegalStateException("the dial is too large to wrap");
        }

        byte[] out = new byte[header + (int) storedTotal];
        out[0] = (byte) 0xaf;
        out[1] = (byte) 0xaf;
        out[2] = (byte) 0xaf;
        out[3] = 0x02;
        putLe32(out, 4, raw.length);
        putLe32(out, 8, headerCrc(raw, 0, raw.length, crcMode));
        putLe32(out, 12, (int) storedTotal);
        putLe32(out, 20, 0);
        out[24] = (byte) blocks;
        out[25] = (byte) (blocks >> 8);

        int at = header;
        for (int i = 0; i < blocks; i++) {
            int off = i * BLOCK_BYTES;
            int length = Math.min(BLOCK_BYTES, raw.length - off);
            int p = BuzzUpload.DIAL_HEADER_BYTES + 2 * i;
            int compressed = Lzo1x.compress(raw, off, length, out, at, dict);
            if (compressed != lengths[i]) {
                throw new IllegalStateException("LZO output changed between passes");
            }
            out[p] = (byte) (compressed | 0x8000); // bit15 set: the watch inflates unconditionally
            out[p + 1] = (byte) ((compressed | 0x8000) >> 8);
            at += compressed;
        }
        putLe32(out, 16, headerCrc(out, header, (int) storedTotal, crcMode));
        return out;
    }

    private static int headerCrc(byte[] data, int off, int len, int crcMode) {
        if (crcMode == CRC_ZERO) return 0;
        if (crcMode == CRC_IEEE) {
            CRC32 crc = new CRC32();
            crc.update(data, off, len);
            return (int) crc.getValue();
        }
        return dialCrc32(data, off, len);
    }

    /**
     * Ensures every 4096-byte block overlapping the background shrinks under LZO1X-1 so that all
     * blocks can be emitted with {@code bit15} set and a stored length strictly below 4096 bytes.
     * Blocks that already shrink are left untouched.
     */
    private static void ensureCompressibleBackground(byte[] raw) {
        int bgStartAll = BACKGROUND_OFFSET;
        int bgEndAll = BACKGROUND_OFFSET + BACKGROUND_BYTES;
        int firstBlock = bgStartAll / BLOCK_BYTES;
        int lastBlock = (bgEndAll - 1) / BLOCK_BYTES;
        int[] dict = Lzo1x.newDictionary();
        byte[] scratch = new byte[Lzo1x.maxCompressedLength(BLOCK_BYTES)];
        int[] masks = {0xF79E, 0xE71C, 0xC618};

        for (int i = firstBlock; i <= lastBlock; i++) {
            int off = i * BLOCK_BYTES;
            int length = Math.min(BLOCK_BYTES, raw.length - off);
            if (Lzo1x.compress(raw, off, length, scratch, 0, dict) < length) {
                continue;
            }
            int regionStart = Math.max(off, bgStartAll);
            int regionEnd = Math.min(off + length, bgEndAll);
            if (((regionStart - bgStartAll) & 1) != 0) regionStart++;
            if (((regionEnd - bgStartAll) & 1) != 0) regionEnd--;

            boolean shrunk = false;
            for (int mask : masks) {
                maskRgb565(raw, regionStart, regionEnd, mask);
                if (Lzo1x.compress(raw, off, length, scratch, 0, dict) < length) {
                    shrunk = true;
                    break;
                }
            }
            if (!shrunk) {
                for (int p = regionStart; p + 3 < regionEnd; p += 4) {
                    raw[p + 2] = raw[p];
                    raw[p + 3] = raw[p + 1];
                }
            }
        }
    }

    private static void maskRgb565(byte[] raw, int start, int end, int mask) {
        for (int p = start; p + 1 < end; p += 2) {
            int v = (raw[p] & 0xff) | ((raw[p + 1] & 0xff) << 8);
            v &= mask;
            raw[p] = (byte) v;
            raw[p + 1] = (byte) (v >> 8);
        }
    }

    /** Custom CRC32 matching NoiseFit's {@code LzoCrcUtils.getCRCNew32}. */
    static int dialCrc32(byte[] data, int off, int len) {
        long crc = 0xffffffffL;
        for (int i = 0; i < len; i++) {
            crc = DIAL_CRC_TABLE[((int) crc ^ data[off + i]) & 0xff]
                    ^ ((crc >>> 8) & 0x00ffffffL);
        }
        return (int) (~crc);
    }

    private static void putLe32(byte[] out, int at, int value) {
        out[at] = (byte) value;
        out[at + 1] = (byte) (value >> 8);
        out[at + 2] = (byte) (value >> 16);
        out[at + 3] = (byte) (value >> 24);
    }
}
