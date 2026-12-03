package com.mangashelf.external.anime;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Locale;

/** 追番日历 RFC 5545 (.ics) 导出工具。 */
final class BangumiCalendarIcs {

    private static final String[] ICS_BYDAY = {"", "MO", "TU", "WE", "TH", "FR", "SA", "SU"};
    private static final DateTimeFormatter UTC_STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

    private BangumiCalendarIcs() {}

    /** 生成标准 RFC 5545 周循环 iCalendar 日历文本（支持全本季或个人追番子集）。 */
    static String buildCalendarIcs(List<BangumiService.CalendarEntry> entries, String calendarName) {
        LocalDate today = LocalDate.now();
        String stamp = ZonedDateTime.now(ZoneOffset.UTC).format(UTC_STAMP);
        StringBuilder sb = new StringBuilder();
        sb.append("BEGIN:VCALENDAR\r\n");
        sb.append("VERSION:2.0\r\n");
        sb.append("PRODID:-//GemiNeko//Anime Schedule//ZH\r\n");
        sb.append("CALSCALE:GREGORIAN\r\n");
        sb.append("METHOD:PUBLISH\r\n");
        sb.append("X-WR-CALNAME:").append(escapeIcs(calendarName == null ? "GemiNeko 新番时刻表" : calendarName)).append("\r\n");
        sb.append("X-WR-TIMEZONE:Asia/Shanghai\r\n");

        for (BangumiService.CalendarEntry e : entries) {
            Integer dow = e.airWeekday();
            if (dow == null || dow < 1 || dow > 7) continue;
            LocalDate firstDate = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.of(dow)));
            String dateStr = firstDate.format(DateTimeFormatter.BASIC_ISO_DATE);
            String title = (e.nameCn() != null && !e.nameCn().isBlank()) ? e.nameCn() : e.name();
            StringBuilder desc = new StringBuilder();
            if (e.airTime() != null && !e.airTime().isBlank()) desc.append(e.airTime());
            if (e.rating() != null && e.rating() > 0) {
                if (!desc.isEmpty()) desc.append(" · ");
                desc.append("Bangumi ★ ").append(String.format(Locale.ROOT, "%.1f", e.rating()));
            }
            if (e.remarks() != null && !e.remarks().isBlank()) {
                if (!desc.isEmpty()) desc.append(" · ");
                desc.append(e.remarks());
            }

            sb.append("BEGIN:VEVENT\r\n");
            sb.append("UID:mangashelf-bgm-").append(e.subjectId()).append("@mangashelf.local\r\n");
            sb.append("DTSTAMP:").append(stamp).append("\r\n");
            sb.append("DTSTART;VALUE=DATE:").append(dateStr).append("\r\n");
            sb.append("RRULE:FREQ=WEEKLY;BYDAY=").append(ICS_BYDAY[dow]).append("\r\n");
            sb.append("SUMMARY:").append(escapeIcs("【新番】" + title)).append("\r\n");
            if (!desc.isEmpty()) {
                sb.append("DESCRIPTION:").append(escapeIcs(desc.toString())).append("\r\n");
            }
            sb.append("END:VEVENT\r\n");
        }
        sb.append("END:VCALENDAR\r\n");
        return sb.toString();
    }

    private static String escapeIcs(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("\r\n", "\\n")
                .replace("\n", "\\n")
                .replace(",", "\\,")
                .replace(";", "\\;");
    }
}
