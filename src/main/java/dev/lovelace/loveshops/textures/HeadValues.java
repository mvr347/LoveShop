package dev.lovelace.loveshops.textures;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Spots a head value that can only draw a default Steve head: a damaged base64 string or a texture
 * hash the skin server cannot hold. A server keeps its old heads.yml, so fixing the bundled file is not enough.
 */
final class HeadValues {
    private static final Pattern TEXTURE = Pattern.compile(
            "\"url\"\\s*:\\s*\"https?://textures\\.minecraft\\.net/texture/[0-9a-f]{40,64}\"\\s*[,}]");

    private HeadValues() {
    }

    /** Only base64 skin values are judged; other formats (URL, hash, material name) pass through. */
    static boolean broken(String value) {
        if (value == null || !value.trim().startsWith("eyJ")) {
            return false;
        }
        try {
            byte[] json = Base64.getDecoder().decode(value.trim());
            return !TEXTURE.matcher(new String(json, StandardCharsets.UTF_8)).find();
        } catch (IllegalArgumentException exception) {
            return true;
        }
    }
}
