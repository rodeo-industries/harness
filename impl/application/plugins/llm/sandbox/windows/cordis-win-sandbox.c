/*
 * cordis-win-sandbox.c — Native Windows AppContainer + Job Object sandbox launcher.
 *
 * Modes:
 *   --run <config-path> [--delete-config]
 *   --revoke-grants <config-path> [--delete-config]
 *   --delete-profile <profile-name>
 *   --sweep-stale <profile-prefix>
 *   --check-reparse <path>
 */
#ifndef _CRT_SECURE_NO_WARNINGS
#define _CRT_SECURE_NO_WARNINGS
#endif
#ifndef UNICODE
#define UNICODE
#endif
#ifndef _UNICODE
#define _UNICODE
#endif
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif

#include <windows.h>
#include <userenv.h>
#include <aclapi.h>
#include <sddl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <wctype.h>

#ifndef PROC_THREAD_ATTRIBUTE_HANDLE_LIST
#define PROC_THREAD_ATTRIBUTE_HANDLE_LIST 0x00020002
#endif
#ifndef PROC_THREAD_ATTRIBUTE_MITIGATION_POLICY
#define PROC_THREAD_ATTRIBUTE_MITIGATION_POLICY 0x00020007
#endif
#ifndef PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES
#define PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES 0x00020009
#endif
#ifndef PROC_THREAD_ATTRIBUTE_CHILD_PROCESS_POLICY
#define PROC_THREAD_ATTRIBUTE_CHILD_PROCESS_POLICY 0x0002000E
#endif
#ifndef PROCESS_CREATION_MITIGATION_POLICY_IMAGE_LOAD_NO_REMOTE_ALWAYS_ON
#define PROCESS_CREATION_MITIGATION_POLICY_IMAGE_LOAD_NO_REMOTE_ALWAYS_ON (0x00000001ULL << 52)
#endif
#ifndef PROCESS_CREATION_MITIGATION_POLICY_IMAGE_LOAD_NO_LOW_LABEL_ALWAYS_ON
#define PROCESS_CREATION_MITIGATION_POLICY_IMAGE_LOAD_NO_LOW_LABEL_ALWAYS_ON (0x00000001ULL << 56)
#endif
#ifndef PROCESS_CREATION_CHILD_PROCESS_RESTRICTED
#define PROCESS_CREATION_CHILD_PROCESS_RESTRICTED 0x01UL
#endif
#ifndef IO_REPARSE_TAG_APPEXECLINK
#define IO_REPARSE_TAG_APPEXECLINK 0x8000001BUL
#endif
#ifndef ACCESS_DENIED_CALLBACK_ACE_TYPE
#define ACCESS_DENIED_CALLBACK_ACE_TYPE 10
#endif
#ifndef ACCESS_DENIED_CALLBACK_OBJECT_ACE_TYPE
#define ACCESS_DENIED_CALLBACK_OBJECT_ACE_TYPE 12
#endif

#define EXIT_LAUNCH_ERR     2
#define EXIT_REPARSE_REJECT 3
#define MAX_WIN32_CMDLINE   32766

#define ACCESS_RX               (FILE_GENERIC_READ | FILE_GENERIC_EXECUTE)
#define ACCESS_RW_FILE          (FILE_GENERIC_READ | FILE_GENERIC_WRITE | DELETE)
#define ACCESS_RW_DIR_NO_DELETE (FILE_GENERIC_READ | FILE_GENERIC_WRITE | FILE_DELETE_CHILD)
#define ACCESS_RWX_FILE         (FILE_GENERIC_READ | FILE_GENERIC_WRITE | FILE_GENERIC_EXECUTE | DELETE)
#define ACCESS_RWX_DIR_NO_DEL   (FILE_GENERIC_READ | FILE_GENERIC_WRITE | FILE_GENERIC_EXECUTE | FILE_DELETE_CHILD)
#define ACCESS_DIR_ATTR         (FILE_LIST_DIRECTORY | FILE_READ_ATTRIBUTES | SYNCHRONIZE)
#define INH_OI_CI               (OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE)
#define INH_IO_OI_CI            (INHERIT_ONLY_ACE | OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE)

typedef struct { wchar_t **items; size_t count, cap; } WStrList;
typedef struct { DWORD mask; BYTE flags; } AceSpec;
typedef enum { ACL_ERR = -1, ACL_MISSING = 0, ACL_ALREADY = 1, ACL_MODIFIED = 2 } AclResult;

typedef struct {
    wchar_t *profile, *cwd, *app, *cmdline, *work_dir, *workspace_root;
    int network_outbound, allow_subprocesses;
    DWORD max_procs;
    uint64_t max_memory;
    WStrList envs, grant_rx, grant_rw, grant_rwx, grant_r, grant_dir_attr;
} RunConfig;

static volatile HANDLE g_active_job = NULL;

static void *xmalloc(size_t n) {
    void *p = malloc(n ? n : 1);
    if (!p) exit(EXIT_LAUNCH_ERR);
    return p;
}

static void wlist_push(WStrList *l, wchar_t *s) {
    if (!s) return;
    if (l->count == l->cap) {
        l->cap = l->cap ? l->cap * 2 : 16;
        l->items = (wchar_t **)realloc(l->items, l->cap * sizeof(wchar_t *));
        if (!l->items) exit(EXIT_LAUNCH_ERR);
    }
    l->items[l->count++] = s;
}

static void wlist_free(WStrList *l) {
    for (size_t i = 0; i < l->count; i++) free(l->items[i]);
    free(l->items);
    l->items = NULL; l->count = l->cap = 0;
}

static wchar_t *wstr_dup(const wchar_t *s) {
    if (!s) return NULL;
    size_t n = (wcslen(s) + 1) * sizeof(wchar_t);
    wchar_t *out = (wchar_t *)xmalloc(n);
    memcpy(out, s, n);
    return out;
}

static wchar_t *utf8_to_wide(const char *s, int len) {
    int need = MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, s, len, NULL, 0);
    if (need <= 0 && len != 0) return NULL;
    wchar_t *out = (wchar_t *)xmalloc(((size_t)need + 1) * sizeof(wchar_t));
    if (need > 0) MultiByteToWideChar(CP_UTF8, MB_ERR_INVALID_CHARS, s, len, out, need);
    out[need] = L'\0';
    return out;
}

static wchar_t *to_long_path(const wchar_t *p, size_t max_len) {
    if (!p || !*p) return wstr_dup(L"");
    if (wcsncmp(p, L"\\\\?\\", 4) == 0 || wcsncmp(p, L"\\\\.\\", 4) == 0) return wstr_dup(p);
    size_t n = wcslen(p);
    wchar_t *norm = (wchar_t *)xmalloc((n + 1) * sizeof(wchar_t));
    for (size_t i = 0; i <= n; i++) norm[i] = (p[i] == L'/') ? L'\\' : p[i];
    if (n <= max_len) return norm;
    if (n >= 3 && iswalpha(norm[0]) && norm[1] == L':' && norm[2] == L'\\') {
        wchar_t *out = (wchar_t *)xmalloc((n + 5) * sizeof(wchar_t));
        wcscpy(out, L"\\\\?\\"); wcscat(out, norm); free(norm); return out;
    }
    if (n >= 2 && norm[0] == L'\\' && norm[1] == L'\\') {
        wchar_t *out = (wchar_t *)xmalloc((n + 7) * sizeof(wchar_t));
        wcscpy(out, L"\\\\?\\UNC\\"); wcscat(out, norm + 2); free(norm); return out;
    }
    return norm;
}

static int path_depth(const wchar_t *p) {
    int d = 0;
    size_t n = p ? wcslen(p) : 0;
    while (n > 0 && (p[n - 1] == L'\\' || p[n - 1] == L'/')) n--;
    for (size_t i = 0; i < n; i++) if (p[i] == L'\\' || p[i] == L'/') d++;
    return d;
}

static int cmp_path_deep_first(const void *a, const void *b) {
    const wchar_t *pa = *(const wchar_t *const *)a, *pb = *(const wchar_t *const *)b;
    int da = path_depth(pa), db = path_depth(pb);
    return (da != db) ? (db - da) : _wcsicmp(pa, pb);
}

static int is_name_surrogate_tag(DWORD tag) {
    return ((tag & 0x20000000UL) != 0) || (tag == IO_REPARSE_TAG_APPEXECLINK);
}

static uint64_t fnv1a_lower_path(const wchar_t *p) {
    uint64_t h = 14695981039346656037ULL;
    for (; *p; p++) {
        wchar_t ch = (*p == L'/') ? L'\\' : towlower(*p);
        h = (h ^ (uint64_t)(ch & 0xFF)) * 1099511628211ULL;
        h = (h ^ (uint64_t)((ch >> 8) & 0xFF)) * 1099511628211ULL;
    }
    return h;
}

static int path_eq_ci(const wchar_t *a, const wchar_t *b) {
    if (!a || !b) return 0;
    while (*a && *b) {
        if (((*a == L'/') ? L'\\' : towlower(*a)) != ((*b == L'/') ? L'\\' : towlower(*b))) return 0;
        a++; b++;
    }
    return *a == L'\0' && *b == L'\0';
}

static DWORD expand_generic_file_mask(DWORD m) {
    DWORD out = m & 0x0FFFFFFFUL;
    if (m & GENERIC_ALL)     out |= FILE_ALL_ACCESS;
    if (m & GENERIC_READ)    out |= FILE_GENERIC_READ;
    if (m & GENERIC_WRITE)   out |= FILE_GENERIC_WRITE;
    if (m & GENERIC_EXECUTE) out |= FILE_GENERIC_EXECUTE;
    return out;
}

static PSID ace_sid_ptr(PACE_HEADER hdr) {
    DWORD sz = hdr->AceSize;
    switch (hdr->AceType) {
        case ACCESS_ALLOWED_ACE_TYPE: case ACCESS_DENIED_ACE_TYPE:
        case SYSTEM_AUDIT_ACE_TYPE: case ACCESS_ALLOWED_CALLBACK_ACE_TYPE:
        case ACCESS_DENIED_CALLBACK_ACE_TYPE:
            return (sz >= 16) ? (PSID)((BYTE *)hdr + 8) : NULL;
        case ACCESS_ALLOWED_OBJECT_ACE_TYPE: case ACCESS_DENIED_OBJECT_ACE_TYPE:
        case ACCESS_ALLOWED_CALLBACK_OBJECT_ACE_TYPE: case ACCESS_DENIED_CALLBACK_OBJECT_ACE_TYPE: {
            if (sz < 12) return NULL;
            DWORD fl = *(const DWORD *)((const BYTE *)hdr + 8);
            DWORD off = 12 + ((fl & 1) ? 16 : 0) + ((fl & 2) ? 16 : 0);
            return (off + 8 <= sz) ? (PSID)((BYTE *)hdr + off) : NULL;
        }
        default: return NULL;
    }
}

static int is_exotic_deny(BYTE t) {
    return t == ACCESS_DENIED_OBJECT_ACE_TYPE ||
           t == ACCESS_DENIED_CALLBACK_ACE_TYPE ||
           t == ACCESS_DENIED_CALLBACK_OBJECT_ACE_TYPE;
}

static int scope_satisfies(PACL dacl, PSID ac_sid, PSID all_pkg, PSID world, DWORD req_mask, int scope) {
    DWORD req = expand_generic_file_mask(req_mask);
    if (req == 0) return 1;
    DWORD rem = req;
    ACL_SIZE_INFORMATION asi;
    if (!GetAclInformation(dacl, &asi, sizeof(asi), AclSizeInformation)) return 0;
    for (DWORD i = 0; i < asi.AceCount; i++) {
        LPVOID raw = NULL;
        if (!GetAce(dacl, i, &raw) || !raw) return 0;
        PACE_HEADER hdr = (PACE_HEADER)raw;
        BYTE fl = hdr->AceFlags;
        int applies = (scope == 0) ? !(fl & INHERIT_ONLY_ACE)
                    : (scope == 1) ? ((fl & CONTAINER_INHERIT_ACE) != 0)
                                   : ((fl & OBJECT_INHERIT_ACE) != 0);
        if (!applies) continue;
        if (is_exotic_deny(hdr->AceType)) return 0;
        if (hdr->AceType == ACCESS_DENIED_ACE_TYPE) {
            PACCESS_DENIED_ACE d = (PACCESS_DENIED_ACE)raw;
            DWORD m = expand_generic_file_mask(d->Mask);
            PSID s = (PSID)&d->SidStart;
            if (world && EqualSid(s, world) && (req & m)) return 0;
            if (((ac_sid && EqualSid(s, ac_sid)) || (all_pkg && EqualSid(s, all_pkg))) && (rem & m)) return 0;
        } else if (hdr->AceType == ACCESS_ALLOWED_ACE_TYPE) {
            PACCESS_ALLOWED_ACE a = (PACCESS_ALLOWED_ACE)raw;
            PSID s = (PSID)&a->SidStart;
            if ((ac_sid && EqualSid(s, ac_sid)) || (all_pkg && EqualSid(s, all_pkg)))
                rem &= ~expand_generic_file_mask(a->Mask);
        }
    }
    return rem == 0;
}

static int dacl_satisfies(PACL dacl, PSID ac_sid, PSID all_pkg, PSID world, DWORD req, int is_dir, int check_inh) {
    if (!dacl) return 1;
    if (!scope_satisfies(dacl, ac_sid, all_pkg, world, req, 0)) return 0;
    if (is_dir && check_inh) {
        if (!scope_satisfies(dacl, ac_sid, all_pkg, world, req, 1)) return 0;
        if (!scope_satisfies(dacl, ac_sid, all_pkg, world, req, 2)) return 0;
    }
    return 1;
}

static int open_pinned_handle(
    const wchar_t *path, DWORD access, int ro_fallback, int ignore_missing,
    HANDLE *out_h, int *out_dir, int *out_writable, DWORD *out_err)
{
    *out_h = INVALID_HANDLE_VALUE; *out_dir = 0; *out_writable = 0; *out_err = 0;
    wchar_t *lp = to_long_path(path, 248);
    DWORD flags = FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT;
    DWORD share = FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE;
    HANDLE h = CreateFileW(lp, access, share, NULL, OPEN_EXISTING, flags, NULL);
    DWORD err = (h == INVALID_HANDLE_VALUE) ? GetLastError() : 0;

    if (h != INVALID_HANDLE_VALUE) {
        *out_writable = (access & WRITE_DAC) != 0;
    } else if (ignore_missing && (err == ERROR_FILE_NOT_FOUND || err == ERROR_PATH_NOT_FOUND)) {
        free(lp); return 0;
    } else if (ro_fallback && err == ERROR_ACCESS_DENIED) {
        *out_err = err;
        h = CreateFileW(lp, READ_CONTROL, share, NULL, OPEN_EXISTING, flags, NULL);
        if (h == INVALID_HANDLE_VALUE) {
            DWORD e2 = GetLastError(); free(lp);
            if (ignore_missing && (e2 == ERROR_FILE_NOT_FOUND || e2 == ERROR_PATH_NOT_FOUND)) return 0;
            *out_err = e2; return -1;
        }
    } else {
        free(lp); *out_err = err; return -1;
    }
    free(lp);

    FILE_ATTRIBUTE_TAG_INFO tag_info;
    if (!GetFileInformationByHandleEx(h, FileAttributeTagInfo, &tag_info, sizeof(tag_info))) {
        *out_err = GetLastError(); CloseHandle(h); return -1;
    }
    if ((tag_info.FileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) &&
        is_name_surrogate_tag(tag_info.ReparseTag)) {
        fprintf(stderr, "cordis-win-sandbox: refusing name-surrogate reparse point (tag=0x%08lX)\n",
                (unsigned long)tag_info.ReparseTag);
        CloseHandle(h); *out_err = ERROR_REPARSE_TAG_MISMATCH; return -2;
    }
    *out_dir = (tag_info.FileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0;
    *out_h = h;
    return 1;
}

static PACL build_replacement_dacl(PACL old_dacl, PSID ac_sid, const AceSpec *specs, size_t nspecs) {
    ACL_SIZE_INFORMATION asi;
    if (!GetAclInformation(old_dacl, &asi, sizeof(asi), AclSizeInformation)) return NULL;
    PACE_HEADER *aces = asi.AceCount ? (PACE_HEADER *)xmalloc(asi.AceCount * sizeof(PACE_HEADER)) : NULL;
    uint8_t *cat = asi.AceCount ? (uint8_t *)xmalloc(asi.AceCount) : NULL;
    DWORD kept = 0, rev = ACL_REVISION;

    for (DWORD i = 0; i < asi.AceCount; i++) {
        LPVOID raw = NULL;
        if (!GetAce(old_dacl, i, &raw) || !raw) { free(aces); free(cat); return NULL; }
        PACE_HEADER hdr = (PACE_HEADER)raw;
        aces[i] = hdr;
        if (hdr->AceFlags & INHERITED_ACE) {
            cat[i] = 3;
        } else {
            PSID s = ace_sid_ptr(hdr);
            if (s && EqualSid(s, ac_sid)) { cat[i] = 0; continue; }
            cat[i] = (hdr->AceType == ACCESS_DENIED_ACE_TYPE || is_exotic_deny(hdr->AceType)) ? 1 : 2;
        }
        kept += hdr->AceSize;
        if (hdr->AceType >= ACCESS_ALLOWED_OBJECT_ACE_TYPE && hdr->AceType <= SYSTEM_ALARM_OBJECT_ACE_TYPE)
            rev = ACL_REVISION_DS;
    }
    DWORD sid_len = nspecs ? GetLengthSid(ac_sid) : 0;
    DWORD acl_size = (DWORD)((sizeof(ACL) + kept + nspecs * (8 + sid_len) + 3) & ~3UL);
    if (acl_size > 65532UL) { free(aces); free(cat); return NULL; }

    PACL out = (PACL)xmalloc(acl_size);
    int ok = InitializeAcl(out, acl_size, rev);
    for (DWORD i = 0; ok && i < asi.AceCount; i++)
        if (cat[i] == 1) ok = AddAce(out, rev, MAXDWORD, aces[i], aces[i]->AceSize);
    for (size_t i = 0; ok && i < nspecs; i++)
        ok = AddAccessAllowedAceEx(out, rev, specs[i].flags, specs[i].mask, ac_sid);
    for (DWORD i = 0; ok && i < asi.AceCount; i++)
        if (cat[i] == 2) ok = AddAce(out, rev, MAXDWORD, aces[i], aces[i]->AceSize);
    for (DWORD i = 0; ok && i < asi.AceCount; i++)
        if (cat[i] == 3) ok = AddAce(out, rev, MAXDWORD, aces[i], aces[i]->AceSize);

    free(aces); free(cat);
    if (!ok) { free(out); return NULL; }
    return out;
}

static void add_spec(AceSpec *arr, size_t *n, DWORD mask, BYTE flags) {
    arr[*n].mask = mask; arr[*n].flags = flags; (*n)++;
}

static AclResult apply_or_revoke_acl(
    const wchar_t *path, PSID ac_sid, PSID all_pkg, PSID world,
    const char *kind, int ignore_missing)
{
    wchar_t mname[64];
    swprintf(mname, 64, L"Local\\CordisAcl_%016llx", (unsigned long long)fnv1a_lower_path(path));
    HANDLE hMutex = CreateMutexW(NULL, FALSE, mname);
    if (hMutex) {
        DWORD wrc = WaitForSingleObject(hMutex, 30000);
        if (wrc != WAIT_OBJECT_0 && wrc != WAIT_ABANDONED) { CloseHandle(hMutex); return ACL_ERR; }
    }

    int is_revoke = (strcmp(kind, "revoke") == 0);
    int allow_already = !is_revoke && strcmp(kind, "rw") != 0 && strcmp(kind, "rwx") != 0;
    HANDLE h = INVALID_HANDLE_VALUE;
    int is_dir = 0, writable = 0;
    DWORD err = 0;
    int orc = open_pinned_handle(path, READ_CONTROL | WRITE_DAC, allow_already, ignore_missing,
                                 &h, &is_dir, &writable, &err);
    AclResult res = (orc == 0) ? ACL_MISSING : ACL_ERR;
    if (orc == 1) {
        PACL old_dacl = NULL; PSECURITY_DESCRIPTOR pSD = NULL;
        DWORD grc = GetSecurityInfo(h, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION,
                                    NULL, NULL, &old_dacl, NULL, &pSD);
        if (grc == ERROR_SUCCESS) {
            if (old_dacl == NULL) {
                /* NULL DACL grants Everyone full access; NEVER overwrite it. */
                res = is_revoke ? ACL_MODIFIED : ACL_ALREADY;
            } else {
                DWORD req = (strcmp(kind, "rx") == 0) ? ACCESS_RX
                          : (strcmp(kind, "r") == 0) ? FILE_GENERIC_READ
                          : (strcmp(kind, "dir_attr") == 0) ? ACCESS_DIR_ATTR : 0;
                int check_inh = (strcmp(kind, "dir_attr") == 0) ? 0 : is_dir;
                if (allow_already && dacl_satisfies(old_dacl, ac_sid, all_pkg, world, req, is_dir, check_inh)) {
                    res = ACL_ALREADY;
                } else if (!writable) {
                    fprintf(stderr, "cordis-win-sandbox: WRITE_DAC denied (err=%lu)\n", (unsigned long)err);
                } else {
                    AceSpec specs[3]; size_t n = 0;
                    if (strcmp(kind, "rw") == 0) {
                        if (is_dir) {
                            add_spec(specs, &n, ACCESS_RW_DIR_NO_DELETE, (BYTE)INH_OI_CI);
                            add_spec(specs, &n, FILE_TRAVERSE, (BYTE)CONTAINER_INHERIT_ACE);
                            add_spec(specs, &n, DELETE, (BYTE)INH_IO_OI_CI);
                        } else add_spec(specs, &n, ACCESS_RW_FILE, 0);
                    } else if (strcmp(kind, "rwx") == 0) {
                        if (is_dir) {
                            add_spec(specs, &n, ACCESS_RWX_DIR_NO_DEL, (BYTE)INH_OI_CI);
                            add_spec(specs, &n, DELETE, (BYTE)INH_IO_OI_CI);
                        } else add_spec(specs, &n, ACCESS_RWX_FILE, 0);
                    } else if (strcmp(kind, "rx") == 0) {
                        add_spec(specs, &n, ACCESS_RX, is_dir ? (BYTE)INH_OI_CI : 0);
                    } else if (strcmp(kind, "r") == 0) {
                        if (is_dir) {
                            add_spec(specs, &n, FILE_GENERIC_READ, (BYTE)INH_OI_CI);
                            add_spec(specs, &n, FILE_TRAVERSE, (BYTE)CONTAINER_INHERIT_ACE);
                        } else add_spec(specs, &n, FILE_GENERIC_READ, 0);
                    } else if (strcmp(kind, "dir_attr") == 0) {
                        add_spec(specs, &n, is_dir ? (ACCESS_DIR_ATTR | FILE_TRAVERSE) : ACCESS_DIR_ATTR, 0);
                    }
                    PACL new_dacl = build_replacement_dacl(old_dacl, ac_sid, specs, n);
                    if (new_dacl) {
                        DWORD src = SetSecurityInfo(h, SE_FILE_OBJECT, DACL_SECURITY_INFORMATION,
                                                    NULL, NULL, new_dacl, NULL);
                        free(new_dacl);
                        if (src == ERROR_SUCCESS) res = ACL_MODIFIED;
                        else fprintf(stderr, "cordis-win-sandbox: SetSecurityInfo failed (err=%lu)\n", (unsigned long)src);
                    }
                }
            }
            if (pSD) LocalFree(pSD);
        }
        CloseHandle(h);
    }
    if (hMutex) { ReleaseMutex(hMutex); CloseHandle(hMutex); }
    return res;
}

static char *unescape_value(const char *s, size_t len, size_t *out_len) {
    char *buf = (char *)xmalloc(len + 1);
    size_t j = 0;
    for (size_t i = 0; i < len; i++) {
        if (s[i] == '\\' && i + 1 < len) {
            i++;
            buf[j++] = (s[i] == 'n') ? '\n' : (s[i] == 'r') ? '\r' : s[i];
        } else buf[j++] = s[i];
    }
    buf[j] = '\0';
    *out_len = j;
    return buf;
}

static int load_run_config(const wchar_t *cfg_path, RunConfig *cfg) {
    memset(cfg, 0, sizeof(*cfg));
    wchar_t *lp = to_long_path(cfg_path, 248);
    HANDLE h = CreateFileW(lp, GENERIC_READ, FILE_SHARE_READ, NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    free(lp);
    if (h == INVALID_HANDLE_VALUE) return 0;

    LARGE_INTEGER fsz;
    if (!GetFileSizeEx(h, &fsz) || fsz.QuadPart < 0 || fsz.QuadPart > (16 * 1024 * 1024)) {
        CloseHandle(h); return 0;
    }
    size_t sz = (size_t)fsz.QuadPart;
    char *data = (char *)xmalloc(sz + 1);
    DWORD total = 0, got = 0;
    while (total < sz && ReadFile(h, data + total, (DWORD)(sz - total), &got, NULL) && got > 0) total += got;
    CloseHandle(h);
    data[total] = '\0';

    char *p = data;
    if (total >= 3 && (unsigned char)p[0] == 0xEF && (unsigned char)p[1] == 0xBB && (unsigned char)p[2] == 0xBF) p += 3;
    #define IS_KEY(lit) (klen == sizeof(lit) - 1 && memcmp(p, lit, sizeof(lit) - 1) == 0)
    while (*p) {
        char *eol = strchr(p, '\n');
        size_t llen = eol ? (size_t)(eol - p) : strlen(p);
        while (llen > 0 && p[llen - 1] == '\r') llen--;
        char *eq = llen ? (char *)memchr(p, '=', llen) : NULL;
        if (eq) {
            size_t klen = (size_t)(eq - p), ulen = 0;
            char *uval = unescape_value(eq + 1, llen - klen - 1, &ulen);
            wchar_t *wval = utf8_to_wide(uval, (int)ulen);
            if (!wval) { free(uval); free(data); return 0; }
            if      (IS_KEY("profile"))            { free(cfg->profile); cfg->profile = wval; }
            else if (IS_KEY("network"))            { cfg->network_outbound = (strcmp(uval, "outbound") == 0); free(wval); }
            else if (IS_KEY("allow_subprocesses")) { cfg->allow_subprocesses = (strcmp(uval, "1") == 0); free(wval); }
            else if (IS_KEY("max_procs"))          { cfg->max_procs = (DWORD)strtoul(uval, NULL, 10); free(wval); }
            else if (IS_KEY("max_memory"))         { cfg->max_memory = (uint64_t)strtoull(uval, NULL, 10); free(wval); }
            else if (IS_KEY("cwd"))                { free(cfg->cwd); cfg->cwd = wval; }
            else if (IS_KEY("app"))                { free(cfg->app); cfg->app = wval; }
            else if (IS_KEY("cmdline"))            { free(cfg->cmdline); cfg->cmdline = wval; }
            else if (IS_KEY("work_dir"))           { free(cfg->work_dir); cfg->work_dir = wval; }
            else if (IS_KEY("workspace_root"))     { free(cfg->workspace_root); cfg->workspace_root = wval; }
            else if (IS_KEY("env"))                wlist_push(&cfg->envs, wval);
            else if (IS_KEY("grant_rx"))           wlist_push(&cfg->grant_rx, wval);
            else if (IS_KEY("grant_rw"))           wlist_push(&cfg->grant_rw, wval);
            else if (IS_KEY("grant_rwx"))          wlist_push(&cfg->grant_rwx, wval);
            else if (IS_KEY("grant_r"))            wlist_push(&cfg->grant_r, wval);
            else if (IS_KEY("grant_dir_attr"))     wlist_push(&cfg->grant_dir_attr, wval);
            else free(wval);
            free(uval);
        }
        if (!eol) break;
        p = eol + 1;
    }
    #undef IS_KEY
    free(data);
    return cfg->profile != NULL;
}

static void free_run_config(RunConfig *cfg) {
    free(cfg->profile); free(cfg->cwd); free(cfg->app);
    free(cfg->cmdline); free(cfg->work_dir); free(cfg->workspace_root);
    wlist_free(&cfg->envs); wlist_free(&cfg->grant_rx); wlist_free(&cfg->grant_rw);
    wlist_free(&cfg->grant_rwx); wlist_free(&cfg->grant_r); wlist_free(&cfg->grant_dir_attr);
}

static wchar_t *build_env_block(const WStrList *envs) {
    size_t total = 2;
    for (size_t i = 0; i < envs->count; i++) total += wcslen(envs->items[i]) + 1;
    wchar_t *block = (wchar_t *)xmalloc(total * sizeof(wchar_t));
    size_t pos = 0;
    for (size_t i = 0; i < envs->count; i++) {
        size_t n = wcslen(envs->items[i]) + 1;
        memcpy(block + pos, envs->items[i], n * sizeof(wchar_t));
        pos += n;
    }
    block[pos++] = L'\0';
    if (pos == 1) block[pos++] = L'\0';
    return block;
}

static int ensure_profile_sid(const wchar_t *profile, PSID *out_sid) {
    *out_sid = NULL;
    HRESULT hr = CreateAppContainerProfile(profile, L"Cordis Sandbox",
                                           L"Cordis Ephemeral AppContainer", NULL, 0, out_sid);
    if (hr == HRESULT_FROM_WIN32(ERROR_ALREADY_EXISTS))
        hr = DeriveAppContainerSidFromAppContainerName(profile, out_sid);
    if (FAILED(hr) || !*out_sid) {
        fprintf(stderr, "cordis-win-sandbox: AppContainer profile failed (hr=0x%08lX)\n", (unsigned long)hr);
        return 0;
    }
    return 1;
}

static int revoke_path_list(WStrList *paths, PSID ac_sid, PSID all_pkg, PSID world) {
    if (paths->count == 0) return 1;
    qsort(paths->items, paths->count, sizeof(wchar_t *), cmp_path_deep_first);
    int all_ok = 1;
    for (size_t i = 0; i < paths->count; i++) {
        AclResult ar = apply_or_revoke_acl(paths->items[i], ac_sid, all_pkg, world, "revoke", 1);
        if (ar == ACL_ERR) all_ok = 0;
    }
    return all_ok;
}

static BOOL WINAPI ctrl_handler(DWORD ctrl_type) {
    (void)ctrl_type;
    HANDLE j = g_active_job;
    if (j) TerminateJobObject(j, 1);
    return FALSE;
}

static void drain_job(HANDLE hJob) {
    if (!hJob) return;
    TerminateJobObject(hJob, 1);
    for (int i = 0; i < 200; i++) {
        JOBOBJECT_BASIC_ACCOUNTING_INFORMATION info;
        if (QueryInformationJobObject(hJob, JobObjectBasicAccountingInformation, &info, sizeof(info), NULL) &&
            info.ActiveProcesses == 0) return;
        Sleep(15);
    }
}

static int cmd_check_reparse(const wchar_t *path) {
    HANDLE h = INVALID_HANDLE_VALUE; int is_dir = 0, writable = 0; DWORD err = 0;
    int rc = open_pinned_handle(path, FILE_READ_ATTRIBUTES, 0, 1, &h, &is_dir, &writable, &err);
    if (rc == 1) { CloseHandle(h); return 0; }
    if (rc == 0) return 0;
    if (rc == -2) return EXIT_REPARSE_REJECT;
    fprintf(stderr, "cordis-win-sandbox: reparse check failed (err=%lu)\n", (unsigned long)err);
    return EXIT_LAUNCH_ERR;
}

static int cmd_delete_profile(const wchar_t *profile) {
    HRESULT hr = DeleteAppContainerProfile(profile);
    if (SUCCEEDED(hr) || hr == HRESULT_FROM_WIN32(ERROR_FILE_NOT_FOUND) ||
        hr == HRESULT_FROM_WIN32(ERROR_PATH_NOT_FOUND)) return 0;
    fprintf(stderr, "cordis-win-sandbox: DeleteAppContainerProfile failed (hr=0x%08lX)\n", (unsigned long)hr);
    return EXIT_LAUNCH_ERR;
}

static int is_pid_alive(DWORD pid) {
    if (pid == 0 || pid == GetCurrentProcessId()) return 1;
    HANDLE h = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!h) return GetLastError() == ERROR_ACCESS_DENIED;
    DWORD code = 0;
    int alive = (GetExitCodeProcess(h, &code) && code == STILL_ACTIVE);
    CloseHandle(h);
    return alive;
}

static int cmd_sweep_stale(const wchar_t *prefix) {
    const wchar_t *reg =
        L"Software\\Classes\\Local Settings\\Software\\Microsoft\\Windows\\CurrentVersion\\AppContainer\\Mappings";
    HKEY hKey = NULL;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, reg, 0, KEY_ENUMERATE_SUB_KEYS | KEY_QUERY_VALUE, &hKey) != ERROR_SUCCESS)
        return 0;
    size_t plen = wcslen(prefix);
    WStrList stale = {0};
    wchar_t sub[256], mon[256];
    for (DWORD idx = 0; ; idx++) {
        DWORD slen = 256, msz = sizeof(mon) - sizeof(wchar_t), mt = 0;
        LONG rc = RegEnumKeyExW(hKey, idx, sub, &slen, NULL, NULL, NULL, NULL);
        if (rc == ERROR_NO_MORE_ITEMS) break;
        if (rc != ERROR_SUCCESS) continue;
        HKEY hSub = NULL;
        if (RegOpenKeyExW(hKey, sub, 0, KEY_QUERY_VALUE, &hSub) != ERROR_SUCCESS) continue;
        mon[0] = L'\0';
        if (RegQueryValueExW(hSub, L"Moniker", NULL, &mt, (LPBYTE)mon, &msz) == ERROR_SUCCESS &&
            mt == REG_SZ && (msz % sizeof(wchar_t)) == 0) {
            mon[msz / sizeof(wchar_t)] = L'\0';
            if (wcslen(mon) >= plen && _wcsnicmp(mon, prefix, plen) == 0) {
                wchar_t *endp = NULL;
                unsigned long pid = wcstoul(mon + plen, &endp, 10);
                if (endp && endp > mon + plen && (*endp == L'.' || *endp == L'\0') && !is_pid_alive((DWORD)pid))
                    wlist_push(&stale, wstr_dup(mon));
            }
        }
        RegCloseKey(hSub);
    }
    RegCloseKey(hKey);
    for (size_t i = 0; i < stale.count; i++) DeleteAppContainerProfile(stale.items[i]);
    wlist_free(&stale);
    return 0;
}

static int cmd_revoke_grants(const wchar_t *cfg_path, int delete_cfg) {
    RunConfig cfg;
    int ok = load_run_config(cfg_path, &cfg);
    if (!ok) {
        free_run_config(&cfg);
        return EXIT_LAUNCH_ERR;
    }
    PSID ac_sid = NULL;
    int revoke_ok = 0;
    if (SUCCEEDED(DeriveAppContainerSidFromAppContainerName(cfg.profile, &ac_sid)) && ac_sid) {
        BYTE wb[SECURITY_MAX_SID_SIZE], ab[SECURITY_MAX_SID_SIZE];
        DWORD wsz = sizeof(wb), asz = sizeof(ab);
        PSID world = CreateWellKnownSid(WinWorldSid, NULL, wb, &wsz) ? (PSID)wb : NULL;
        PSID allpkg = CreateWellKnownSid(WinBuiltinAnyPackageSid, NULL, ab, &asz) ? (PSID)ab : NULL;
        WStrList all = {0};
        if (cfg.work_dir) wlist_push(&all, wstr_dup(cfg.work_dir));
        if (cfg.workspace_root) wlist_push(&all, wstr_dup(cfg.workspace_root));
        const WStrList *ls[] = { &cfg.grant_rw, &cfg.grant_rwx, &cfg.grant_r, &cfg.grant_dir_attr, &cfg.grant_rx };
        for (size_t k = 0; k < 5; k++)
            for (size_t i = 0; i < ls[k]->count; i++) wlist_push(&all, wstr_dup(ls[k]->items[i]));
        revoke_ok = revoke_path_list(&all, ac_sid, allpkg, world);
        wlist_free(&all);
        FreeSid(ac_sid);
    } else {
        fprintf(stderr, "cordis-win-sandbox: DeriveAppContainerSidFromAppContainerName failed during revoke\n");
    }
    free_run_config(&cfg);
    if (delete_cfg && revoke_ok) DeleteFileW(cfg_path);
    return revoke_ok ? 0 : EXIT_LAUNCH_ERR;
}

static int cmd_run(const wchar_t *cfg_path, int delete_cfg) {
    RunConfig cfg;
    int ok = load_run_config(cfg_path, &cfg);
    if (!ok || !cfg.cmdline || !*cfg.cmdline || wcslen(cfg.cmdline) > MAX_WIN32_CMDLINE) {
        fprintf(stderr, "cordis-win-sandbox: invalid config or command line\n");
        free_run_config(&cfg);
        return EXIT_LAUNCH_ERR;
    }

    PSID ac_sid = NULL;
    if (!ensure_profile_sid(cfg.profile, &ac_sid)) { free_run_config(&cfg); return EXIT_LAUNCH_ERR; }

    BYTE wb[SECURITY_MAX_SID_SIZE], ab[SECURITY_MAX_SID_SIZE];
    DWORD wsz = sizeof(wb), asz = sizeof(ab);
    PSID world = CreateWellKnownSid(WinWorldSid, NULL, wb, &wsz) ? (PSID)wb : NULL;
    PSID allpkg = CreateWellKnownSid(WinBuiltinAnyPackageSid, NULL, ab, &asz) ? (PSID)ab : NULL;

    WStrList applied = {0};
    int exit_code = EXIT_LAUNCH_ERR;
    HANDLE hJob = NULL;
    wchar_t *env_block = NULL, *app_lp = NULL;
    LPPROC_THREAD_ATTRIBUTE_LIST attr_list = NULL;

    /* 1. Apply ACL grants (work_dir & workspace_root are required; fail closed) */
    struct { const WStrList *list; const char *kind; } batches[] = {
        { &cfg.grant_rx, "rx" }, { &cfg.grant_rwx, "rwx" }, { &cfg.grant_rw, "rw" },
        { &cfg.grant_r, "r" }, { &cfg.grant_dir_attr, "dir_attr" }
    };
    for (size_t b = 0; b < 5; b++) {
        for (size_t i = 0; i < batches[b].list->count; i++) {
            const wchar_t *p = batches[b].list->items[i];
            int req = path_eq_ci(p, cfg.work_dir) || path_eq_ci(p, cfg.workspace_root);
            AclResult ar = apply_or_revoke_acl(p, ac_sid, allpkg, world, batches[b].kind, !req);
            if (ar == ACL_ERR || (req && ar == ACL_MISSING)) goto cleanup;
            if (ar == ACL_MODIFIED) wlist_push(&applied, wstr_dup(p));
        }
    }

    /* 2. Configure Job Object (kill-on-close, active-process, job-memory, all UI limits) */
    hJob = CreateJobObjectW(NULL, NULL);
    if (!hJob) goto cleanup;
    {
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION ext;
        memset(&ext, 0, sizeof(ext));
        ext.BasicLimitInformation.LimitFlags =
            JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE | JOB_OBJECT_LIMIT_DIE_ON_UNHANDLED_EXCEPTION;
        if (!cfg.allow_subprocesses) {
            ext.BasicLimitInformation.LimitFlags |= JOB_OBJECT_LIMIT_ACTIVE_PROCESS;
            ext.BasicLimitInformation.ActiveProcessLimit = 1;
        } else if (cfg.max_procs > 0) {
            ext.BasicLimitInformation.LimitFlags |= JOB_OBJECT_LIMIT_ACTIVE_PROCESS;
            ext.BasicLimitInformation.ActiveProcessLimit = cfg.max_procs;
        }
        if (cfg.max_memory > 0) {
            ext.BasicLimitInformation.LimitFlags |= JOB_OBJECT_LIMIT_JOB_MEMORY;
            ext.JobMemoryLimit = (SIZE_T)cfg.max_memory;
        }
        JOBOBJECT_BASIC_UI_RESTRICTIONS ui;
        ui.UIRestrictionsClass =
            JOB_OBJECT_UILIMIT_HANDLES | JOB_OBJECT_UILIMIT_READCLIPBOARD |
            JOB_OBJECT_UILIMIT_WRITECLIPBOARD | JOB_OBJECT_UILIMIT_SYSTEMPARAMETERS |
            JOB_OBJECT_UILIMIT_DISPLAYSETTINGS | JOB_OBJECT_UILIMIT_GLOBALATOMS |
            JOB_OBJECT_UILIMIT_DESKTOP | JOB_OBJECT_UILIMIT_EXITWINDOWS;
        if (!SetInformationJobObject(hJob, JobObjectExtendedLimitInformation, &ext, sizeof(ext)) ||
            !SetInformationJobObject(hJob, JobObjectBasicUIRestrictions, &ui, sizeof(ui)))
            goto cleanup;
    }

    /* 3. Prepare inheritable std handles (Java ProcessBuilder owns pipes/NUL) */
    HANDLE hIn = GetStdHandle(STD_INPUT_HANDLE);
    HANDLE hOut = GetStdHandle(STD_OUTPUT_HANDLE);
    HANDLE hErr = GetStdHandle(STD_ERROR_HANDLE);
    HANDLE hlist[3], raw_std[3] = { hIn, hOut, hErr };
    DWORD hcount = 0;
    for (int i = 0; i < 3; i++) {
        HANDLE h = raw_std[i];
        DWORD cmode = 0;
        if (!h || h == INVALID_HANDLE_VALUE) continue;
        if (GetFileType(h) == FILE_TYPE_CHAR && GetConsoleMode(h, &cmode)) continue;
        SetHandleInformation(h, HANDLE_FLAG_INHERIT, HANDLE_FLAG_INHERIT);
        int dup = 0;
        for (DWORD j = 0; j < hcount; j++) if (hlist[j] == h) dup = 1;
        if (!dup) hlist[hcount++] = h;
    }

    /* 4. PROC_THREAD_ATTRIBUTE_LIST: HANDLE_LIST + SECURITY_CAPABILITIES + MITIGATION + CHILD_POLICY */
    DWORD acnt = 2 + (hcount > 0 ? 1 : 0) + (!cfg.allow_subprocesses ? 1 : 0);
    SIZE_T asize = 0;
    InitializeProcThreadAttributeList(NULL, acnt, 0, &asize);
    if (asize == 0) goto cleanup;
    attr_list = (LPPROC_THREAD_ATTRIBUTE_LIST)xmalloc(asize);
    if (!InitializeProcThreadAttributeList(attr_list, acnt, 0, &asize)) goto cleanup;

    BYTE cap_buf[SECURITY_MAX_SID_SIZE];
    SID_AND_ATTRIBUTES cap_attr;
    SECURITY_CAPABILITIES sc;
    memset(&sc, 0, sizeof(sc));
    sc.AppContainerSid = ac_sid;
    if (cfg.network_outbound) {
        DWORD csz = sizeof(cap_buf);
        if (!CreateWellKnownSid(WinCapabilityInternetClientSid, NULL, cap_buf, &csz)) goto cleanup;
        cap_attr.Sid = (PSID)cap_buf; cap_attr.Attributes = SE_GROUP_ENABLED;
        sc.Capabilities = &cap_attr; sc.CapabilityCount = 1;
    }

    DWORD64 mit = PROCESS_CREATION_MITIGATION_POLICY_IMAGE_LOAD_NO_REMOTE_ALWAYS_ON |
                  PROCESS_CREATION_MITIGATION_POLICY_IMAGE_LOAD_NO_LOW_LABEL_ALWAYS_ON;
    DWORD child_pol = PROCESS_CREATION_CHILD_PROCESS_RESTRICTED;
    if ((hcount > 0 && !UpdateProcThreadAttribute(attr_list, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, hlist, hcount * sizeof(HANDLE), NULL, NULL)) ||
        !UpdateProcThreadAttribute(attr_list, 0, PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES, &sc, sizeof(sc), NULL, NULL) ||
        !UpdateProcThreadAttribute(attr_list, 0, PROC_THREAD_ATTRIBUTE_MITIGATION_POLICY, &mit, sizeof(mit), NULL, NULL) ||
        (!cfg.allow_subprocesses && !UpdateProcThreadAttribute(attr_list, 0, PROC_THREAD_ATTRIBUTE_CHILD_PROCESS_POLICY, &child_pol, sizeof(child_pol), NULL, NULL)))
        goto cleanup;

    /* 5. Create suspended AppContainer process, assign to Job Object, resume, wait */
    env_block = build_env_block(&cfg.envs);
    if (cfg.app && *cfg.app) app_lp = to_long_path(cfg.app, 259);

    STARTUPINFOEXW si;
    memset(&si, 0, sizeof(si));
    si.StartupInfo.cb = sizeof(si);
    si.StartupInfo.dwFlags = STARTF_USESTDHANDLES | STARTF_USESHOWWINDOW;
    si.StartupInfo.wShowWindow = SW_HIDE;
    si.StartupInfo.hStdInput = hIn; si.StartupInfo.hStdOutput = hOut; si.StartupInfo.hStdError = hErr;
    si.lpAttributeList = attr_list;

    PROCESS_INFORMATION pi;
    memset(&pi, 0, sizeof(pi));
    DWORD cflags = CREATE_SUSPENDED | EXTENDED_STARTUPINFO_PRESENT | CREATE_NO_WINDOW | CREATE_UNICODE_ENVIRONMENT;
    if (!CreateProcessW(app_lp, cfg.cmdline, NULL, NULL, hcount > 0 ? TRUE : FALSE, cflags,
                        env_block, (cfg.cwd && *cfg.cwd) ? cfg.cwd : NULL, &si.StartupInfo, &pi)) {
        fprintf(stderr, "cordis-win-sandbox: CreateProcessW failed (err=%lu)\n", (unsigned long)GetLastError());
        goto cleanup;
    }
    if (!AssignProcessToJobObject(hJob, pi.hProcess) || ResumeThread(pi.hThread) == (DWORD)-1) {
        TerminateProcess(pi.hProcess, 1);
        CloseHandle(pi.hThread); CloseHandle(pi.hProcess);
        goto cleanup;
    }
    CloseHandle(pi.hThread);

    g_active_job = hJob;
    SetConsoleCtrlHandler(ctrl_handler, TRUE);
    WaitForSingleObject(pi.hProcess, INFINITE);
    DWORD child_ec = 1;
    GetExitCodeProcess(pi.hProcess, &child_ec);
    CloseHandle(pi.hProcess);
    g_active_job = NULL;
    exit_code = (int)child_ec;

cleanup:
    if (hJob) { drain_job(hJob); CloseHandle(hJob); }
    {
        int revoke_ok = revoke_path_list(&applied, ac_sid, allpkg, world);
        /* Only delete cfg_path AFTER all modified ACLs are confirmed revoked so
           win32.clj can detect interrupted/failed runs by cfg_path still existing. */
        if (delete_cfg && revoke_ok) DeleteFileW(cfg_path);
    }
    wlist_free(&applied);
    if (attr_list) { DeleteProcThreadAttributeList(attr_list); free(attr_list); }
    free(app_lp); free(env_block); FreeSid(ac_sid); free_run_config(&cfg);
    return exit_code;
}

int wmain(int argc, wchar_t **argv) {
    if (argc < 3) {
        fprintf(stderr, "usage: cordis-win-sandbox <--run|--revoke-grants|--delete-profile|--sweep-stale|--check-reparse> <arg> [--delete-config]\n");
        return EXIT_LAUNCH_ERR;
    }
    int delete_cfg = (argc >= 4 && wcscmp(argv[3], L"--delete-config") == 0);
    if (wcscmp(argv[1], L"--run") == 0)            return cmd_run(argv[2], delete_cfg);
    if (wcscmp(argv[1], L"--revoke-grants") == 0)  return cmd_revoke_grants(argv[2], delete_cfg);
    if (wcscmp(argv[1], L"--delete-profile") == 0) return cmd_delete_profile(argv[2]);
    if (wcscmp(argv[1], L"--sweep-stale") == 0)    return cmd_sweep_stale(argv[2]);
    if (wcscmp(argv[1], L"--check-reparse") == 0)  return cmd_check_reparse(argv[2]);
    fprintf(stderr, "cordis-win-sandbox: unknown mode\n");
    return EXIT_LAUNCH_ERR;
}
