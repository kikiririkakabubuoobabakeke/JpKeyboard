// 名前付きパイプで変換を受ける。接続（テキストサービス1つ）ごとに、読む役と変換する役のスレッドを持つ。
// 変換中に新しい要求が来たら、走っている推論を打ち切り、最新の要求だけを変換する（古い結果は返さない）。
#pragma once

#include <string>

#include "engine.h"

namespace jpkbd {

class PipeServer {
public:
    PipeServer(Engine &engine, std::wstring name) : engine_(engine), name_(std::move(name)) {}
    void start();

private:
    void accept_loop();
    void serve(void *pipe);

    Engine &engine_;
    std::wstring name_;
};

}  // namespace jpkbd
