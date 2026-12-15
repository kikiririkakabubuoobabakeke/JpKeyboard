// テキストサービス（TSF）の共通の値。GUID はこのキーボードのために作ったもの。
#pragma once

#include <windows.h>
#include <msctf.h>

#include <atomic>

namespace jpkbd {

// {41AF4A4F-01DF-485E-A089-26CB58BB9085}
inline constexpr CLSID kClsidTextService = {0x41af4a4f, 0x01df, 0x485e, {0xa0, 0x89, 0x26, 0xcb, 0x58, 0xbb, 0x90, 0x85}};
// {71C2510D-E8E0-4639-8296-39C02FAE1F76}
inline constexpr GUID kGuidProfile = {0x71c2510d, 0xe8e0, 0x4639, {0x82, 0x96, 0x39, 0xc0, 0x2f, 0xae, 0x1f, 0x76}};
// 入力中の文字（下線）{35607B46-E4E1-48F4-902F-F529CC76B815}
inline constexpr GUID kGuidAttrInput = {0x35607b46, 0xe4e1, 0x48f4, {0x90, 0x2f, 0xf5, 0x29, 0xcc, 0x76, 0xb8, 0x15}};
// 候補を選んでいる文節（太い下線）{C22203E1-1C57-4829-9C79-52071829F1BE}
inline constexpr GUID kGuidAttrFocus = {0xc22203e1, 0x1c57, 0x4829, {0x9c, 0x79, 0x52, 0x07, 0x18, 0x29, 0xf1, 0xbe}};
// 入力モードの表示（タスクバーの「あ」「A」）。Windows が決めている GUID_LBI_INPUTMODE
inline constexpr GUID kGuidLbiInputMode = {0x2c77a81e, 0x41cc, 0x4178, {0xa3, 0xa7, 0x5f, 0x8a, 0x98, 0x75, 0x68, 0xe6}};

inline constexpr LANGID kLangId = MAKELANGID(LANG_JAPANESE, SUBLANG_JAPANESE_JAPAN);
inline constexpr wchar_t kDescription[] = L"JpKeyboard";

extern HINSTANCE g_instance;
// DLL の中で生きているオブジェクトとロックの数。0 なら DLL を外してよい
extern std::atomic<long> g_object_count;

inline void dll_add_ref() { ++g_object_count; }
inline void dll_release() { --g_object_count; }

}  // namespace jpkbd
