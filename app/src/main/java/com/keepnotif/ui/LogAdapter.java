package com.keepnotif.ui;

import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.keepnotif.R;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 事件日志列表：一行一条，等宽字体；判定关键词按结果着色。 */
final class LogAdapter extends RecyclerView.Adapter<LogAdapter.VH> {

    private final List<LogStore.Line> items = new ArrayList<>();
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);

    void submit(List<LogStore.Line> lines) {
        items.clear();
        items.addAll(lines);
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_log, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        LogStore.Line line = items.get(position);
        String time = line.ts <= 0 ? "--" : timeFormat.format(new Date(line.ts));
        SpannableString text = new SpannableString(time + "  " + line.msg);
        int color = verdictColor(line.msg);
        if (color != 0) {
            int end = time.length() + 2 + firstWordLength(line.msg);
            text.setSpan(new ForegroundColorSpan(color), time.length() + 2, end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        h.tvLine.setText(text);
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    /** 只高亮行首的判定词，其余部分保持正文色。 */
    private static int verdictColor(String msg) {
        if (msg.startsWith("KILL_BG")) return 0xFF4C8DF6;
        if (msg.startsWith("KEEP")) return 0xFF43A047;
        if (msg.startsWith("SKIP")) return 0xFF9E9E9E;
        if (msg.startsWith("PASS")) return 0xFF757575;
        return 0;
    }

    private static int firstWordLength(String msg) {
        int sp = msg.indexOf(' ');
        return sp < 0 ? msg.length() : sp;
    }

    static final class VH extends RecyclerView.ViewHolder {
        final TextView tvLine;

        VH(@NonNull View itemView) {
            super(itemView);
            tvLine = itemView.findViewById(R.id.tvLogLine);
        }
    }
}
