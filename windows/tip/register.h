// COM とテキストサービス（TSF）への登録。regsvr32 から呼ばれる。
#pragma once

namespace jpkbd {

bool register_server();
void unregister_server();
bool register_profile();
void unregister_profile();
bool register_categories();
void unregister_categories();

}  // namespace jpkbd
