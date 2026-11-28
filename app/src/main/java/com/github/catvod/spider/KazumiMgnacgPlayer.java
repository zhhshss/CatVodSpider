package com.github.catvod.spider;

import android.util.Base64;

import org.json.JSONTokener;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.HttpUrl;

/** Decodes the public cloudplay template exactly as its browser setting.js does. */
final class KazumiMgnacgPlayer {
    static String decode(String html) throws Exception {
        Document document = Jsoup.parse(html);
        Element orderMeta = document.selectFirst("meta[charset=UTF-8][id]");
        Element keyMeta = document.selectFirst("meta[name=viewport][id]");
        if (orderMeta == null || keyMeta == null) throw new IOException("Mgnacg player template changed");
        String order = orderMeta.id(), key = keyMeta.id();
        if (!order.matches("now_[0-9]{10}") || !key.matches("now_[A-Za-z0-9]{10}"))
            throw new IOException("Mgnacg player template changed");
        order = order.substring(4); key = key.substring(4);
        StringBuilder seed = new StringBuilder();
        for (char c = '0'; c <= '9'; c++) {
            int i = order.indexOf(c);
            if (i < 0 || i != order.lastIndexOf(c)) throw new IOException("Mgnacg player permutation is invalid");
            seed.append(key.charAt(i));
        }
        // This fixed suffix is part of the public JavaScript codec, not an account credential.
        byte[] digest = MessageDigest.getInstance("MD5").digest((seed + "Mknacg123321").getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte value : digest) hex.append(Character.forDigit((value & 255) >>> 4, 16)).append(Character.forDigit(value & 15, 16));
        Matcher config = Pattern.compile("\\bvar\\s+config\\s*=\\s*").matcher(html);
        if (!config.find()) throw new IOException("Mgnacg player config is missing");
        String object = html.substring(config.end());
        Matcher field = Pattern.compile("[\"']url[\"']\\s*:\\s*").matcher(object);
        if (!field.find()) throw new IOException("Mgnacg player URL is missing");
        // The surrounding JavaScript object contains trailing commas unsupported by Android JSONTokener.
        Object parsed = new JSONTokener(object.substring(field.end())).nextValue();
        if (!(parsed instanceof String)) throw new IOException("Mgnacg player URL is invalid");
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(hex.substring(16).getBytes(StandardCharsets.UTF_8), "AES"),
                new IvParameterSpec(hex.substring(0, 16).getBytes(StandardCharsets.UTF_8)));
        String target = new String(cipher.doFinal(Base64.decode((String) parsed, Base64.DEFAULT)), StandardCharsets.UTF_8);
        HttpUrl url = HttpUrl.parse(target);
        if (url == null || !url.isHttps() || !url.username().isEmpty() || !url.password().isEmpty()
                || !url.encodedPath().endsWith(".mp4")) throw new IOException("Mgnacg player returned an unsupported media URL");
        return url.toString();
    }
}
