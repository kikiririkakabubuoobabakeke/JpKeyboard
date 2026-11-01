package dev.jpkeyboard.tagger;

/** タガーの結果。json は検証済みの JSON オブジェクト（失敗時は onError） */
oneway interface ITaggerCallback {
    void onResult(int requestId, String json);
    void onError(int requestId, String message);
}
