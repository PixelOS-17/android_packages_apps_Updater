/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */
package net.pixelos.ota.download;

import android.content.Context;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.util.Log;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.MalformedURLException;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class OkHttpDownloadClient implements DownloadClient {

    private static final String TAG = "OkHttpDownloadClient";

    private static final int READ_BUFFER_SIZE = 64 * 1024;
    private static final int WRITE_BUFFER_SIZE = 128 * 1024;
    private static final int CONNECT_TIMEOUT_SECONDS = 15;
    private static final int DUPLICATE_CONNECT_TIMEOUT_SECONDS = 5;
    private static final int READ_TIMEOUT_SECONDS = 30;
    private static final long PROGRESS_SAMPLE_INTERVAL_MS = 500;

    // https://tools.ietf.org/html/rfc6249
    // https://tools.ietf.org/html/rfc5988#section-5
    private static final Pattern DUPLICATE_LINK_PATTERN = Pattern.compile(
            "(?i)<([^>]+)>\\s*;\\s*rel=duplicate(?:.*pri=([0-9]+).*|.*)?");

    private final OkHttpClient mClient;
    private final Context mContext;
    private final HttpUrl mUrl;
    private final File mDestination;
    private final DownloadClient.ProgressListener mProgressListener;
    private final DownloadClient.DownloadCallback mCallback;
    private final boolean mUseDuplicateLinks;

    private DownloadThread mDownloadThread;
    private volatile Call mCurrentCall;
    private volatile boolean mCancelled;

    private static final class ResponseHeaders implements DownloadClient.Headers {
        private final okhttp3.Headers mHeaders;

        private ResponseHeaders(okhttp3.Headers headers) {
            mHeaders = headers;
        }

        @Override
        public String get(String name) {
            return mHeaders.get(name);
        }
    }

    OkHttpDownloadClient(OkHttpClient httpClient, Context context, String url, File destination,
            DownloadClient.ProgressListener progressListener,
            DownloadClient.DownloadCallback callback,
            boolean useDuplicateLinks) throws IOException {
        HttpUrl parsedUrl = HttpUrl.parse(url);
        if (parsedUrl == null) {
            throw new MalformedURLException("Invalid download URL: " + url);
        }
        OkHttpClient baseClient = httpClient != null ? httpClient : new OkHttpClient();
        mClient = baseClient.newBuilder()
                .cache(null)
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .followRedirects(!useDuplicateLinks)
                .followSslRedirects(false)
                .build();
        mContext = context != null ? context.getApplicationContext() : null;
        mUrl = parsedUrl;
        mDestination = destination;
        mProgressListener = progressListener;
        mCallback = callback;
        mUseDuplicateLinks = useDuplicateLinks;
    }

    @Override
    public void start() {
        if (mDownloadThread != null) {
            Log.e(TAG, "Already downloading");
            return;
        }
        downloadFileInternalCommon(false, null);
    }

    @Override
    public void resume() {
        if (mDownloadThread != null) {
            Log.e(TAG, "Already downloading");
            return;
        }
        if (!mDestination.exists()) {
            mCallback.onFailure(false);
            return;
        }
        long offset = mDestination.length();
        downloadFileInternalCommon(true, "bytes=" + offset + "-");
    }

    @Override
    public void cancel() {
        if (mDownloadThread == null) {
            Log.e(TAG, "Not downloading");
            return;
        }
        mCancelled = true;
        Call call = mCurrentCall;
        if (call != null) {
            call.cancel();
        }
        mDownloadThread.interrupt();
        mDownloadThread = null;
    }

    private void downloadFileInternalCommon(boolean resume, String rangeHeader) {
        if (mDownloadThread != null) {
            Log.wtf(TAG, "Already downloading");
            return;
        }

        mDownloadThread = new DownloadThread(resume, rangeHeader);
        mDownloadThread.start();
    }

    private static boolean isSuccessCode(int statusCode) {
        return (statusCode / 100) == 2;
    }

    private static boolean isRedirectCode(int statusCode) {
        return (statusCode / 100) == 3;
    }

    private static boolean isPartialContentCode(int statusCode) {
        return statusCode == 206;
    }

    private class DownloadThread extends Thread {

        private long mTotalBytes = 0;
        private long mTotalBytesRead = 0;

        private long mCurSampleBytes = 0;
        private long mLastMillis = 0;
        private long mSpeed = -1;
        private long mEta = -1;
        private double mLastEta = -1;

        private final boolean mResume;
        private final String mRangeHeader;

        private DownloadThread(boolean resume, String rangeHeader) {
            super("UpdaterDownload");
            mResume = resume;
            mRangeHeader = rangeHeader;
        }

        private boolean isCancelled() {
            return mCancelled || isInterrupted();
        }

        private Request buildRequest(HttpUrl url) {
            Request.Builder builder = new Request.Builder()
                    .url(url)
                    .header("Accept-Encoding", "identity");
            String userAgent = System.getProperty("http.agent");
            if (userAgent != null && !userAgent.isEmpty()) {
                builder.header("User-Agent", userAgent);
            }
            if (mRangeHeader != null) {
                builder.header("Range", mRangeHeader);
            }
            return builder.build();
        }

        private Response executeCall(OkHttpClient client, HttpUrl url) throws IOException {
            if (isCancelled()) {
                throw new IOException("Download cancelled");
            }
            Call call = client.newCall(buildRequest(url));
            mCurrentCall = call;
            if (isCancelled()) {
                call.cancel();
                throw new IOException("Download cancelled");
            }
            return call.execute();
        }

        private void calculateSpeed(long now) {
            final long delta = now - mLastMillis;
            if (delta >= PROGRESS_SAMPLE_INTERVAL_MS) {
                final long curSpeed = ((mTotalBytesRead - mCurSampleBytes) * 1000) / delta;
                if (mSpeed == -1) {
                    mSpeed = curSpeed;
                } else {
                    mSpeed = ((mSpeed * 3) + curSpeed) / 4;
                }

                mLastMillis = now;
                mCurSampleBytes = mTotalBytesRead;
            }
        }

        // Ref: mozilla-central DownloadsCommon.sys.mjs smoothSeconds()
        private void calculateEta() {
            if (mSpeed <= 0 || mTotalBytes <= 0) return;

            double rawSeconds = (double) (mTotalBytes - mTotalBytesRead) / mSpeed;

            // Apply smoothing only when the new value is more than half the previous;
            // large drops (e.g. after resume) are accepted immediately.
            if (mLastEta >= 0 && rawSeconds > mLastEta / 2) {
                double diff = rawSeconds - mLastEta;
                // Asymmetric: trust 30% of a decrease, only 10% of an increase.
                rawSeconds = mLastEta + (diff < 0 ? 0.3 : 0.1) * diff;

                // If the change is tiny (< 5 s or < 5%), nudge by a small amount
                // so the display shows forward progress rather than freezing.
                diff = rawSeconds - mLastEta;
                double diffPct = (diff / mLastEta) * 100;
                if (Math.abs(diff) < 5 || Math.abs(diffPct) < 5) {
                    rawSeconds = mLastEta - (diff < 0 ? 0.4 : 0.2);
                }
            }

            // Never show zero seconds while still downloading.
            mLastEta = Math.max(rawSeconds, 1.0);
            mEta = (long) mLastEta;
        }

        private Response handleDuplicateLinks(Response redirectResponse) throws IOException {
            String protocol = mUrl.scheme();

            class DuplicateLink {
                private final String mLinkUrl;
                private final int mPriority;

                private DuplicateLink(String linkUrl, int priority) {
                    mLinkUrl = linkUrl;
                    mPriority = priority;
                }
            }

            PriorityQueue<DuplicateLink> duplicates = null;
            List<String> linkHeaders = redirectResponse.headers("Link");
            if (!linkHeaders.isEmpty()) {
                duplicates = new PriorityQueue<>(linkHeaders.size(),
                        Comparator.comparingInt(d -> d.mPriority));
                for (String field : linkHeaders) {
                    Matcher matcher = DUPLICATE_LINK_PATTERN.matcher(field);
                    if (matcher.matches()) {
                        String linkUrl = matcher.group(1);
                        String pri = matcher.group(2);
                        int priority = 999999;
                        if (pri != null) {
                            try {
                                priority = Integer.parseInt(pri);
                            } catch (NumberFormatException e) {
                                Log.w(TAG, "Ignoring invalid duplicate link priority: " + pri);
                            }
                        }
                        duplicates.add(new DuplicateLink(linkUrl, priority));
                        Log.d(TAG, "Adding duplicate link " + linkUrl);
                    } else {
                        Log.d(TAG, "Ignoring link " + field);
                    }
                }
            }

            String newUrl = redirectResponse.header("Location");
            redirectResponse.close();

            int connectTimeout = (duplicates != null && !duplicates.isEmpty())
                    ? DUPLICATE_CONNECT_TIMEOUT_SECONDS
                    : CONNECT_TIMEOUT_SECONDS;
            OkHttpClient mirrorClient = mClient.newBuilder()
                    .connectTimeout(connectTimeout, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .build();

            for (;;) {
                try {
                    HttpUrl resolved = newUrl != null ? mUrl.resolve(newUrl) : null;
                    if (resolved == null) {
                        throw new IOException("Invalid redirect URL: " + newUrl);
                    }
                    if (!resolved.scheme().equals(protocol)) {
                        // If we hadn't handled duplicate links, we wouldn't have
                        // used this url.
                        throw new IOException("Protocol changes are not allowed");
                    }
                    Log.d(TAG, "Downloading from " + resolved);
                    Response mirrorResponse = executeCall(mirrorClient, resolved);
                    if (isSuccessCode(mirrorResponse.code())) {
                        return mirrorResponse;
                    }
                    if (duplicates == null || duplicates.isEmpty()) {
                        return mirrorResponse;
                    }
                    int code = mirrorResponse.code();
                    mirrorResponse.close();
                    throw new IOException("Server replied with " + code);
                } catch (IOException e) {
                    if (!isCancelled() && duplicates != null && !duplicates.isEmpty()) {
                        DuplicateLink link = duplicates.poll();
                        if (link != null) {
                            newUrl = link.mLinkUrl;
                            Log.e(TAG, "Using duplicate link " + link.mLinkUrl, e);
                        }
                    } else {
                        throw e;
                    }
                }
            }
        }

        private void reserveSpace(long bytes) throws IOException {
            if (bytes <= 0 || mContext == null) {
                return;
            }
            StorageManager storageManager = mContext.getSystemService(StorageManager.class);
            if (storageManager == null) {
                return;
            }
            File parent = mDestination.getParentFile();
            if (parent == null) {
                return;
            }
            UUID uuid;
            try {
                uuid = storageManager.getUuidForPath(parent);
            } catch (FileNotFoundException e) {
                Log.w(TAG, "Could not resolve storage UUID for " + parent, e);
                return;
            }
            storageManager.allocateBytes(uuid, bytes);
        }

        @Override
        public void run() {
            Response response = null;
            try {
                response = executeCall(mClient, mUrl);
                int responseCode = response.code();

                if (mUseDuplicateLinks && isRedirectCode(responseCode)) {
                    response = handleDuplicateLinks(response);
                    responseCode = response.code();
                }

                if (mResume && isPartialContentCode(responseCode)) {
                    mTotalBytesRead = mDestination.length();
                    Log.d(TAG, "The server fulfilled the partial content request");
                } else if (mResume || !isSuccessCode(responseCode)) {
                    Log.e(TAG, "The server replied with code " + responseCode);
                    mCallback.onFailure(isCancelled(), responseCode);
                    return;
                }

                ResponseBody body = response.body();
                if (body == null) {
                    throw new IOException("Empty response body");
                }

                long contentLength = body.contentLength();
                reserveSpace(contentLength);

                mCallback.onResponse(new ResponseHeaders(response.headers()));

                try (
                        InputStream inputStream = body.byteStream();
                        OutputStream outputStream = new BufferedOutputStream(
                                new FileOutputStream(mDestination, mResume), WRITE_BUFFER_SIZE)
                ) {
                    mTotalBytes = contentLength >= 0 ? contentLength + mTotalBytesRead : -1;
                    mLastMillis = SystemClock.elapsedRealtime();
                    mCurSampleBytes = mTotalBytesRead;

                    byte[] buffer = new byte[READ_BUFFER_SIZE];
                    long lastProgressMillis = mLastMillis;
                    int count;
                    while (!isCancelled() && (count = inputStream.read(buffer)) > 0) {
                        outputStream.write(buffer, 0, count);
                        mTotalBytesRead += count;
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastProgressMillis >= PROGRESS_SAMPLE_INTERVAL_MS) {
                            calculateSpeed(now);
                            calculateEta();
                            lastProgressMillis = now;
                            if (mProgressListener != null) {
                                mProgressListener.update(mTotalBytesRead, mTotalBytes, mSpeed,
                                        mEta);
                            }
                        }
                    }
                    if (!isCancelled() && mProgressListener != null) {
                        mProgressListener.update(mTotalBytesRead, mTotalBytes, mSpeed, mEta);
                    }

                    outputStream.flush();
                }

                if (isCancelled()) {
                    mCallback.onFailure(true);
                } else {
                    mCallback.onSuccess();
                }
            } catch (IOException e) {
                Log.e(TAG, "Error downloading file", e);
                mCallback.onFailure(isCancelled());
            } finally {
                mCurrentCall = null;
                if (response != null) {
                    response.close();
                }
            }
        }
    }
}
