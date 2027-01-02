package com.oriontv.plus;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

public class LiveGroupAdapter extends RecyclerView.Adapter<LiveGroupAdapter.VH> {

    public interface Listener {
        void onGroup(String group);

        /** 遥控器方向键把焦点移到某个分组时触发（无需按 OK） */
        void onGroupFocus(String group);
    }

    private final List<String> items = new ArrayList<>();
    private final Listener listener;
    private String selected = "";

    public LiveGroupAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<String> list) {
        items.clear();
        if (list != null) {
            items.addAll(list);
        }
        notifyDataSetChanged();
    }

    public List<String> items() {
        return items;
    }

    public void setSelected(String group) {
        String next = group == null ? "" : group;
        if (next.equals(selected)) {
            return;
        }
        int oldPos = items.indexOf(selected);
        int newPos = items.indexOf(next);
        selected = next;
        if (oldPos >= 0) {
            notifyItemChanged(oldPos);
        }
        if (newPos >= 0 && newPos != oldPos) {
            notifyItemChanged(newPos);
        }
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_live_group, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        final String group = items.get(position);
        h.name.setText(group);
        h.name.setTextColor(group.equals(selected) ? 0xFF22C55E : 0xFF9DAAB6);
        h.name.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (listener != null) {
                    listener.onGroup(group);
                }
            }
        });
        h.name.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                // 触屏模式下滚动列表引起的焦点变化不自动切分组，只有遥控器/方向键操作才触发
                if (hasFocus && !v.isInTouchMode() && listener != null) {
                    listener.onGroupFocus(group);
                }
            }
        });
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        final TextView name;

        VH(View v) {
            super(v);
            name = (TextView) v;
        }
    }
}
