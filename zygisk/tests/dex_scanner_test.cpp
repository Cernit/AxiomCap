#include "dex_scanner.h"

#include <algorithm>
#include <cassert>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <string>
#include <vector>
#include <zlib.h>

namespace {

void push_le16(std::vector<uint8_t>& buf, uint16_t v) {
  buf.push_back(static_cast<uint8_t>(v & 0xFFU));
  buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFFU));
}

void push_le32(std::vector<uint8_t>& buf, uint32_t v) {
  buf.push_back(static_cast<uint8_t>(v & 0xFFU));
  buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFFU));
  buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFFU));
  buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFFU));
}

void write_le32(std::vector<uint8_t>& buf, size_t off, uint32_t v) {
  buf[off + 0] = static_cast<uint8_t>(v & 0xFFU);
  buf[off + 1] = static_cast<uint8_t>((v >> 8) & 0xFFU);
  buf[off + 2] = static_cast<uint8_t>((v >> 16) & 0xFFU);
  buf[off + 3] = static_cast<uint8_t>((v >> 24) & 0xFFU);
}

void push_uleb128(std::vector<uint8_t>& buf, uint32_t v) {
  do {
    uint8_t b = static_cast<uint8_t>(v & 0x7FU);
    v >>= 7;
    if (v != 0) b |= 0x80U;
    buf.push_back(b);
  } while (v != 0);
}

void align4(std::vector<uint8_t>& buf) {
  while ((buf.size() & 3U) != 0) buf.push_back(0);
}

// Builds a minimal, structurally valid DEX 039 file containing one obfuscated class
// with a `(String, param1_desc)V` method whose bytecode executes `const-string` on `literal`.
std::vector<uint8_t> build_synthetic_dex(const std::string& class_desc,
                                         const std::string& method_name,
                                         const std::string& param1_desc,
                                         const std::string& literal,
                                         bool use_jumbo = false) {
  // Strings (must be unique; indices 0..5)
  std::vector<std::string> strings = {
      "V",
      "Ljava/lang/String;",
      param1_desc,
      class_desc,
      method_name,
      literal,
      "VLL",
  };
  // Types: 0="V", 1="Ljava/lang/String;", 2=param1_desc, 3=class_desc
  // Proto 0: shorty=6 ("VLL"), return_type=0 ("V"), params=[1, 2]
  // Method 0: class_idx=3, proto_idx=0, name_idx=4

  std::vector<uint8_t> dex(0x70, 0);
  // Magic "dex\n039\0"
  std::memcpy(dex.data(), "dex\n039\0", 8);
  write_le32(dex, 0x24, 0x70);        // header_size
  write_le32(dex, 0x28, 0x12345678U); // endian_tag

  uint32_t string_ids_off = static_cast<uint32_t>(dex.size());
  dex.resize(dex.size() + strings.size() * 4, 0);

  uint32_t type_ids_off = static_cast<uint32_t>(dex.size());
  for (uint32_t i = 0; i < 4; ++i) push_le32(dex, i);

  uint32_t proto_ids_off = static_cast<uint32_t>(dex.size());
  push_le32(dex, 6);  // shorty_idx ("VLL")
  push_le32(dex, 0);  // return_type_idx ("V")
  size_t proto_params_off_patch = dex.size();
  push_le32(dex, 0);  // parameters_off (patched below)

  uint32_t method_ids_off = static_cast<uint32_t>(dex.size());
  push_le16(dex, 3);  // class_idx
  push_le16(dex, 0);  // proto_idx
  push_le32(dex, 4);  // name_idx

  uint32_t class_defs_off = static_cast<uint32_t>(dex.size());
  push_le32(dex, 3);  // class_idx
  push_le32(dex, 1);  // access_flags = public
  push_le32(dex, 0xFFFFFFFFU);  // superclass_idx = NO_INDEX
  push_le32(dex, 0);  // interfaces_off
  push_le32(dex, 0xFFFFFFFFU);  // source_file_idx
  push_le32(dex, 0);  // annotations_off
  size_t class_data_off_patch = dex.size();
  push_le32(dex, 0);  // class_data_off (patched below)
  push_le32(dex, 0);  // static_values_off

  // Parameters type_list: [type 1, type 2]
  align4(dex);
  uint32_t params_off = static_cast<uint32_t>(dex.size());
  write_le32(dex, proto_params_off_patch, params_off);
  push_le32(dex, 2);
  push_le16(dex, 1);
  push_le16(dex, 2);

  // String data items
  for (size_t i = 0; i < strings.size(); ++i) {
    uint32_t s_off = static_cast<uint32_t>(dex.size());
    write_le32(dex, string_ids_off + i * 4, s_off);
    push_uleb128(dex, static_cast<uint32_t>(strings[i].size()));
    dex.insert(dex.end(), strings[i].begin(), strings[i].end());
    dex.push_back(0);
  }

  // Code item for method 0
  align4(dex);
  uint32_t code_off = static_cast<uint32_t>(dex.size());
  push_le16(dex, 4);  // registers_size
  push_le16(dex, 3);  // ins_size
  push_le16(dex, 0);  // outs_size
  push_le16(dex, 0);  // tries_size
  push_le32(dex, 0);  // debug_info_off
  if (!use_jumbo) {
    push_le32(dex, 4);        // insns_size = 4 code units
    push_le16(dex, 0x0000);   // nop
    push_le16(dex, 0x001A);   // const-string v0, string@5
    push_le16(dex, 5);
    push_le16(dex, 0x000E);   // return-void
  } else {
    push_le32(dex, 4);        // insns_size = 4 code units
    push_le16(dex, 0x001B);   // const-string/jumbo v0, string@5
    push_le32(dex, 5);
    push_le16(dex, 0x000E);   // return-void
  }

  // Class data item: 0 static fields, 0 instance fields, 0 direct methods, 1 virtual method (idx 0)
  uint32_t class_data_off = static_cast<uint32_t>(dex.size());
  write_le32(dex, class_data_off_patch, class_data_off);
  push_uleb128(dex, 0);
  push_uleb128(dex, 0);
  push_uleb128(dex, 0);
  push_uleb128(dex, 1);
  push_uleb128(dex, 0);         // method_idx_diff = 0
  push_uleb128(dex, 1);         // access_flags = public
  push_uleb128(dex, code_off);  // code_off

  write_le32(dex, 0x20, static_cast<uint32_t>(dex.size()));  // file_size
  write_le32(dex, 0x38, static_cast<uint32_t>(strings.size()));
  write_le32(dex, 0x3C, string_ids_off);
  write_le32(dex, 0x40, 4);
  write_le32(dex, 0x44, type_ids_off);
  write_le32(dex, 0x48, 1);
  write_le32(dex, 0x4C, proto_ids_off);
  write_le32(dex, 0x58, 1);
  write_le32(dex, 0x5C, method_ids_off);
  write_le32(dex, 0x60, 1);
  write_le32(dex, 0x64, class_defs_off);
  return dex;
}

// Writes a minimal ZIP (APK) containing named entries (stored or raw-deflated).
void write_synthetic_apk(const std::string& path,
                         const std::vector<std::pair<std::string, std::vector<uint8_t>>>& entries,
                         bool compress) {
  std::vector<uint8_t> zip;
  struct CdRec {
    std::string name;
    uint16_t method;
    uint32_t comp_size;
    uint32_t uncomp_size;
    uint32_t lfh_off;
  };
  std::vector<CdRec> cds;

  for (const auto& [name, content] : entries) {
    std::vector<uint8_t> payload = content;
    uint16_t method = 0;
    if (compress) {
      method = 8;
      std::vector<uint8_t> deflated(compressBound(static_cast<uLong>(content.size())) + 64);
      z_stream zs{};
      assert(deflateInit2(&zs, Z_DEFAULT_COMPRESSION, Z_DEFLATED, -MAX_WBITS, 8, Z_DEFAULT_STRATEGY) == Z_OK);
      zs.next_in = const_cast<Bytef*>(content.data());
      zs.avail_in = static_cast<uInt>(content.size());
      zs.next_out = deflated.data();
      zs.avail_out = static_cast<uInt>(deflated.size());
      assert(deflate(&zs, Z_FINISH) == Z_STREAM_END);
      deflated.resize(zs.total_out);
      deflateEnd(&zs);
      payload = std::move(deflated);
    }

    uint32_t lfh_off = static_cast<uint32_t>(zip.size());
    push_le32(zip, 0x04034B50U);
    push_le16(zip, 20);
    push_le16(zip, 0);
    push_le16(zip, method);
    push_le16(zip, 0);
    push_le16(zip, 0);
    push_le32(zip, 0);
    push_le32(zip, static_cast<uint32_t>(payload.size()));
    push_le32(zip, static_cast<uint32_t>(content.size()));
    push_le16(zip, static_cast<uint16_t>(name.size()));
    push_le16(zip, 0);
    zip.insert(zip.end(), name.begin(), name.end());
    zip.insert(zip.end(), payload.begin(), payload.end());

    cds.push_back({name, method, static_cast<uint32_t>(payload.size()),
                   static_cast<uint32_t>(content.size()), lfh_off});
  }

  uint32_t cd_off = static_cast<uint32_t>(zip.size());
  for (const auto& rec : cds) {
    push_le32(zip, 0x02014B50U);
    push_le16(zip, 20);
    push_le16(zip, 20);
    push_le16(zip, 0);
    push_le16(zip, rec.method);
    push_le16(zip, 0);
    push_le16(zip, 0);
    push_le32(zip, 0);
    push_le32(zip, rec.comp_size);
    push_le32(zip, rec.uncomp_size);
    push_le16(zip, static_cast<uint16_t>(rec.name.size()));
    push_le16(zip, 0);
    push_le16(zip, 0);
    push_le16(zip, 0);
    push_le16(zip, 0);
    push_le32(zip, 0);
    push_le32(zip, rec.lfh_off);
    zip.insert(zip.end(), rec.name.begin(), rec.name.end());
  }
  uint32_t cd_size = static_cast<uint32_t>(zip.size()) - cd_off;

  push_le32(zip, 0x06054B50U);
  push_le16(zip, 0);
  push_le16(zip, 0);
  push_le16(zip, static_cast<uint16_t>(cds.size()));
  push_le16(zip, static_cast<uint16_t>(cds.size()));
  push_le32(zip, cd_size);
  push_le32(zip, cd_off);
  push_le16(zip, 0);

  std::ofstream out(path, std::ios::binary | std::ios::trunc);
  assert(out.good());
  out.write(reinterpret_cast<const char*>(zip.data()), static_cast<std::streamsize>(zip.size()));
  assert(out.good());
}

void test_obfuscated_list_and_function0_and_jumbo() {
  // 1. Obfuscated OkHttp 3.x style (String, List)V
  auto dex1 = build_synthetic_dex("La/b/c;", "a", "Ljava/util/List;",
                                  "Certificate pinning failure!\n  Peer certificate chain:", false);
  auto r1 = axiom::scan_dex_bytes_for_okhttp_pinner(dex1.data(), dex1.size());
  assert(r1.dex_files_scanned == 1);
  assert(!r1.timed_out);
  assert(r1.candidates.size() == 1);
  assert(r1.candidates[0].class_name == "a.b.c");
  assert(r1.candidates[0].method_name == "a");
  assert(r1.candidates[0].kind == axiom::OkHttpPinMethodKind::kList);
  assert(r1.candidates[0].param1_desc == "Ljava/util/List;");

  // 2. Obfuscated OkHttp 4.x style (String, obfuscated Function0)V with const-string/jumbo
  auto dex2 = build_synthetic_dex("Lo0/g;", "b", "Lx0/a;", "Certificate pinning failure!", true);
  auto r2 = axiom::scan_dex_bytes_for_okhttp_pinner(dex2.data(), dex2.size());
  assert(r2.candidates.size() == 1);
  assert(r2.candidates[0].class_name == "o0.g");
  assert(r2.candidates[0].method_name == "b");
  assert(r2.candidates[0].kind == axiom::OkHttpPinMethodKind::kFunction0);
  assert(r2.candidates[0].param1_desc == "Lx0/a;");

  // 3. Non-matching string produces 0 candidates
  auto dex3 = build_synthetic_dex("La/b/d;", "c", "Ljava/util/List;", "unrelated message", false);
  auto r3 = axiom::scan_dex_bytes_for_okhttp_pinner(dex3.data(), dex3.size());
  assert(r3.dex_files_scanned == 1);
  assert(r3.candidates.empty());

  // 4. Rejects non-callable JDK param1 like (String, String)V even if string exists
  auto dex4 = build_synthetic_dex("La/b/e;", "c", "Ljava/lang/String;", "Certificate pinning failure!", false);
  auto r4 = axiom::scan_dex_bytes_for_okhttp_pinner(dex4.data(), dex4.size());
  assert(r4.candidates.empty());
}

void test_truncated_and_malformed_dex_safe() {
  auto valid = build_synthetic_dex("La/b/c;", "a", "Ljava/util/List;", "Certificate pinning failure!", false);
  // Every prefix truncation must return cleanly without crashing under ASan/UBSan.
  for (size_t cut = 0; cut < valid.size(); ++cut) {
    auto r = axiom::scan_dex_bytes_for_okhttp_pinner(valid.data(), cut);
    (void)r;
  }
  // Corrupt offsets
  auto bad = valid;
  write_le32(bad, 0x3C, 0xFFFFFF00U);  // bogus string_ids_off
  assert(axiom::scan_dex_bytes_for_okhttp_pinner(bad.data(), bad.size()).candidates.empty());
}

void test_apk_stored_and_deflated_scan() {
  auto benign = build_synthetic_dex("Lcom/foo/Bar;", "x", "Ljava/util/List;", "hello", false);
  auto target = build_synthetic_dex("Lp/q/r;", "z", "Lkotlin/jvm/functions/Function0;",
                                    "Certificate pinning failure!", false);
  std::string tmp_stored = "/tmp/axiom_dex_test_stored.apk";
  std::string tmp_deflated = "/tmp/axiom_dex_test_deflated.apk";

  write_synthetic_apk(tmp_stored,
                      {{"classes.dex", benign}, {"assets/classes99.dex", target}, {"classes2.dex", target}},
                      /*compress=*/false);
  auto rs = axiom::scan_apk_file_for_okhttp_pinner(tmp_stored, 300);
  assert(rs.dex_files_scanned == 2);  // assets/classes99.dex ignored
  assert(rs.candidates.size() == 1);
  assert(rs.candidates[0].class_name == "p.q.r");
  assert(rs.candidates[0].method_name == "z");

  write_synthetic_apk(tmp_deflated, {{"classes.dex", target}}, /*compress=*/true);
  auto rd = axiom::scan_apk_file_for_okhttp_pinner(tmp_deflated, 300);
  assert(rd.dex_files_scanned == 1);
  assert(rd.candidates.size() == 1);
  assert(rd.candidates[0].class_name == "p.q.r");

  std::remove(tmp_stored.c_str());
  std::remove(tmp_deflated.c_str());
}

void test_cache_file_roundtrip_and_invalidation() {
  std::vector<axiom::DexPinCandidate> list = {
      {"a.b.c", "d", "Lx/y/z;", axiom::OkHttpPinMethodKind::kFunction0},
      {"a.b.c", "e", "Ljava/util/List;", axiom::OkHttpPinMethodKind::kList},
  };
  std::string serialized = axiom::serialize_dex_cache_file("com.example.app", 42, 1700000123, list);

  std::vector<axiom::DexPinCandidate> parsed;
  assert(axiom::parse_dex_cache_file(serialized, "com.example.app", 42, 1700000123, &parsed));
  assert(parsed == list);

  // Version code mismatch invalidates cache
  assert(!axiom::parse_dex_cache_file(serialized, "com.example.app", 43, 1700000123, &parsed));
  // APK mtime mismatch invalidates cache
  assert(!axiom::parse_dex_cache_file(serialized, "com.example.app", 42, 1700000999, &parsed));
  // Package mismatch invalidates cache
  assert(!axiom::parse_dex_cache_file(serialized, "com.other.app", 42, 1700000123, &parsed));

  // Negative cache (empty entries) roundtrips validly
  std::string neg = axiom::serialize_dex_cache_file("com.empty.app", 7, 1700000555, {});
  assert(axiom::parse_dex_cache_file(neg, "com.empty.app", 7, 1700000555, &parsed));
  assert(parsed.empty());

  // Injection / malformed entries rejected
  assert(!axiom::parse_dex_candidates_wire("a.b.c|d;rm|1|Ljava/util/List;\n", &parsed));
  assert(!axiom::parse_dex_candidates_wire("a.b.c|d|9|Ljava/util/List;\n", &parsed));

  // Expired deadline sets timed_out cleanly without crashing
  auto dex = build_synthetic_dex("La/b/c;", "a", "Ljava/util/List;", "Certificate pinning failure!", false);
  auto r_to = axiom::scan_dex_bytes_for_okhttp_pinner(dex.data(), dex.size(), /*deadline_steady_ms=*/1);
  assert(r_to.timed_out);
}

}  // namespace

int main() {
  test_obfuscated_list_and_function0_and_jumbo();
  test_truncated_and_malformed_dex_safe();
  test_apk_stored_and_deflated_scan();
  test_cache_file_roundtrip_and_invalidation();
  std::puts("dex_scanner_test: ALL PASSED");
  return 0;
}
