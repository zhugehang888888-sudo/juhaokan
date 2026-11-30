package com.oriontv.plus;

import android.content.res.ColorStateList;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

public class EpisodeAdapter extends RecyclerView.Adapter<EpisodeAdapter.VH> {

    public interface Listener {
        void onEpisode(int index);
    }

    private final List<String> items = new ArrayList<>();
    private final Listener listener;
    private int selected = 0;

    /** 焦点态：绿底配深色字；已选态：深底配绿字；普通态：白字 */
    private static final ColorStateList TEXT_COLORS = new ColorStateList(
            new int[][]{
                    new int[]{android.R.attr.state_focused},
                    new int[]{android.R.attr.state_selected},
                    new int[]{}
            },
            new int[]{0xFF04170B, 0xFF22C55E, 0xFFF2F6F9});

    public EpisodeAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<String> labels, int selected) {
        items.clear();
        if (labels != null) {
            items.addAll(labels);
        }
        this.selected = selected;
        notifyDataSetChanged();
    }

    public String labelOf(int index) {
        return index >= 0 && index < items.size() ? items.get(index) : "";
    }

    /** 最长名称字数，用于按名称长度自适应列数，避免长剧集名被截断 */
    public int maxLabelLength() {
        int max = 0;
        for (String s : items) {
            if (s != null) {
                max = Math.max(max, s.length());
            }
        }
        return max;
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_episode, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, final int position) {
        String label = items.get(position);
        h.text.setText(label == null ? "" : label);
        h.text.setSelected(position == selected);
        h.text.setTextColor(TEXT_COLORS);
        h.text.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selected = position;
                notifyDataSetChanged();
                if (listener != null) {
                    listener.onEpisode(position);
                }
            }
        });
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        final TextView text;

        VH(View v) {
            super(v);
            text = (TextView) v;
        }
    }
}
