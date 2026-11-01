// CapsLock を全角・半角の切り替えにする。Shift+CapsLock は本来の CapsLock のまま通す。
//
// 低水準のキーボードのフックで CapsLock を受け、入力中のアプリのスレッドにこのキーボードのテキストサービスが
// 読み込まれていれば（隠しウィンドウがあれば）、切り替えの知らせを送ってキーを捨てる。
// 読み込まれていなければ（ほかのキーボードを使っているなど）、CapsLock をそのまま通す。
#pragma once

#include "../common/names.h"

namespace jpkbd {

class CapsHook {
public:
    bool install();
    void uninstall();
};

}  // namespace jpkbd
