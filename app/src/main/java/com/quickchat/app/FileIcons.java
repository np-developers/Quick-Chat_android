package com.quickchat.app;

import java.util.Locale;

/** File-type artwork, same drawables and same extension mapping as the File Manager app (ic_ft_*). */
public final class FileIcons {
    private FileIcons() { }

    /** Folder-shaped artwork (folders, archives) is drawn bigger than the page-shaped file icons. */
    public static boolean big(int res) {
        return res == R.drawable.ic_ft_folder || res == R.drawable.ic_ft_zip;
    }

    public static int folder() { return R.drawable.ic_ft_folder; }

    public static int forName(String name, String cat) {
        String e = "";
        if (name != null) {
            int i = name.lastIndexOf('.');
            if (i >= 0 && i < name.length() - 1) e = name.substring(i + 1).toLowerCase(Locale.ROOT);
        }
        switch (e) {
            case "pdf": return R.drawable.ic_ft_pdf;
            case "rtf": return R.drawable.ic_ft_rtf;
            case "docx": return R.drawable.ic_ft_docx;
            case "doc": case "odt": case "docm": case "dotx": case "dot": case "dotm": case "pages": case "wps": case "odg":
                return R.drawable.ic_ft_doc;
            case "csv": return R.drawable.ic_ft_csv;
            case "xlsx": return R.drawable.ic_ft_xlsx;
            case "xls": case "ods": case "xlsm": case "xltx": case "xlt": case "xlsb": case "numbers": case "tsv":
                return R.drawable.ic_ft_xls;
            case "pptx": return R.drawable.ic_ft_pptx;
            case "ppt": case "odp": case "pptm": case "pot": case "potx": case "pps": case "ppsx": case "key":
                return R.drawable.ic_ft_ppt;
            case "rar": return R.drawable.ic_ft_rar;
            case "zip": case "7z": case "tar": case "gz": case "tgz": case "bz2": case "xz": case "iso": case "cab":
            case "zst": case "lz": case "lzma": case "z": case "livp":
                return R.drawable.ic_ft_zip;
            case "md": return R.drawable.ic_ft_md;
            case "txt": case "log": case "ini": case "cfg": case "conf": case "tex": case "vcf": case "ics":
                return R.drawable.ic_ft_text;
            case "json": return R.drawable.ic_ft_json;
            case "html": case "htm": return R.drawable.ic_ft_html;
            case "css": return R.drawable.ic_ft_css;
            case "js": return R.drawable.ic_ft_js;
            case "java": return R.drawable.ic_ft_java;
            case "xml": return R.drawable.ic_ft_xml;
            case "kt": case "py": case "c": case "cpp": case "h": case "sql": case "rb": case "go": case "rs":
            case "swift": case "cs": case "lua": case "bat": case "sh": case "php": case "ts": case "yml": case "yaml":
                return R.drawable.ic_ft_code;
            case "epub": case "mobi": case "azw3": case "fb2": case "djvu": case "xps": case "oxps":
                return R.drawable.ic_ft_ebook;
            case "apk": case "apks": case "xapk": return R.drawable.ic_ft_apk;
            case "ttf": case "otf": case "woff": case "woff2": return R.drawable.ic_ft_font;
            case "svg": return R.drawable.ic_ft_image;
            default: break;
        }
        if ("Images".equals(cat)) return R.drawable.ic_ft_image;
        if ("Videos".equals(cat)) return R.drawable.ic_ft_video;
        if ("Audio".equals(cat) || "Voice".equals(cat)) return R.drawable.ic_ft_audio;
        if ("APKs".equals(cat)) return R.drawable.ic_ft_apk;
        return R.drawable.ic_ft_file;
    }
}
