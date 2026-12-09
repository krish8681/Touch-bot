package com.krish.niftyconfluence;

import com.krish.niftyconfluence.core.ScripIndex;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Downloads Dhan's instrument list and keeps the few ids the bot needs (see {@link ScripIndex}). */
final class ScripMaster {
    static final String URL = "https://images.dhan.co/api-data/api-scrip-master.csv";

    private ScripMaster() {}

    static ScripIndex.Result fetch(OkHttpClient http, Set<String> symbols, LocalDate today) throws IOException {
        OkHttpClient c = http.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(5, TimeUnit.MINUTES).build();
        try (Response r = c.newCall(new Request.Builder().url(URL).build()).execute()) {
            if (!r.isSuccessful() || r.body() == null) throw new IOException("instrument list HTTP " + r.code());
            try (BufferedReader in = new BufferedReader(new InputStreamReader(r.body().byteStream(), StandardCharsets.UTF_8))) {
                return ScripIndex.scan(in, symbols, today);
            }
        }
    }
}
