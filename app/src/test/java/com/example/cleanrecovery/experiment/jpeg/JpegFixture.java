package com.example.cleanrecovery.experiment.jpeg;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** Fixed 8x8 baseline JPEGs generated once with JDK 17's JPEG encoder. */
public final class JpegFixture {
    private JpegFixture() {}

    // The twelve solid-colour images share identical tables and scan headers.
    private static final String HEADER =
            "ffd8ffe000104a46494600010200000100010000ffdb004300080606070605080707070909080a0c140d0c0b" +
            "0b0c1912130f141d1a1f1e1d1a1c1c20242e2720222c231c1c2837292c30313434341f27393d38323c2e3334" +
            "32ffdb0043010909090c0b0c180d0d1832211c21323232323232323232323232323232323232323232323232" +
            "3232323232323232323232323232323232323232323232323232ffc000110800080008030122000211010311" +
            "01ffc4001f0000010501010101010100000000000000000102030405060708090a0bffc400b5100002010303" +
            "020403050504040000017d01020300041105122131410613516107227114328191a1082342b1c11552d1f024" +
            "33627282090a161718191a25262728292a3435363738393a434445464748494a535455565758595a63646566" +
            "6768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7" +
            "b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9faffc400" +
            "1f0100030101010101010101010000000000000102030405060708090a0bffc400b511000201020404030407" +
            "05040400010277000102031104052131061241510761711322328108144291a1b1c109233352f0156272d10a" +
            "162434e125f11718191a262728292a35363738393a434445464748494a535455565758595a63646566676869" +
            "6a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9" +
            "bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9faffda000c030100" +
            "02110311003f00";

    private static String scanAndEnd(int color) {
        switch (color) {
            case 0x3366ff: return "c7a28a2bf4c3e74fffd9";
            case 0x123456: return "f2da28a2bd43cd3fffd9";
            case 0x991122: return "f3ba28a2b8cfbc3fffd9";
            case 0x1199ff: return "8e8a28afd08fcecfffd9";
            case 0x5599aa: return "9e8a28af48f00fffd9";
            case 0x000001: return "f9fe8a28a00fffd9";
            case 0x4499ff: return "b7451457dd1f247fffd9";
            case 0xccaa44: return "ea68a28af8c3d63fffd9";
            case 0x119955: return "c8a28a2b94f883ffd9";
            case 0x115544: return "f3ea28a2acf08fffd9";
            case 0xff1100: return "e568a28af933f6b3ffd9";
            case 0x1122ee: return "f33a28a2bf5d3c93ffd9";
            default: throw new IllegalArgumentException("No JPEG fixture for this RGB value");
        }
    }

    public static byte[] image(int color) throws IOException {
        String encoded = HEADER + scanAndEnd(color);
        byte[] bytes = new byte[encoded.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int high = Character.digit(encoded.charAt(i * 2), 16);
            int low = Character.digit(encoded.charAt(i * 2 + 1), 16);
            if (high < 0 || low < 0) throw new IOException("Invalid fixture hex");
            bytes[i] = (byte) (high << 4 | low);
        }
        return bytes;
    }

    public static byte[] pair() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(new byte[] {0, 1, 2, 3});
        bytes.write(image(0xff1100));
        bytes.write(image(0x1122ee));
        return bytes.toByteArray();
    }
}
