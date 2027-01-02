package com.oriontv.plus;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

public class LiveChannelAdapter extends RecyclerView.Adapter<LiveChannelAdapter.VH> {

    public interface Listener {
        void onPlay(LiveChannel channel);

        /** 遥控器方向键把焦点移到某个频道时触发（无需按 OK） */
        void onFocus(LiveChannel channel);
    }

    private final List<LiveChannel> items = new ArrayList<>();
    private final Listener listener;
    private int playingNumber = -1;

    public LiveChannelAdapter(Listener listener) {
        this.listener = listener;
    }

    public void setItems(List<LiveChannel> list) {
        items.clear();
        if (list != null) {
            items.addAll(list);
        }
        notifyDataSetChanged();
    }

    public void setPlaying(int number) {
        // 只刷新旧/新两条，避免整表重绑导致遥控器焦点丢失、换台按键失效
        int oldPos = -1;
        int newPos = -1;
        for (int i = 0; i < items.size(); i++) {
            int num = items.get(i).number;
            if (num == playingNumber) {
                oldPos = i;
            }
            if (num == number) {
                newPos = i;
            }
        }
        playingNumber = number;
        if (oldPos >= 0 && oldPos != newPos) {
            notifyItemChanged(oldPos);
        }
        if (newPos >= 0) {
            notifyItemChanged(newPos);
        }
    }

    public List<LiveChannel> items() {
        return items;
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_live_channel, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull final VH h, int position) {
        final LiveChannel c = items.get(position);
        h.num.setText(String.valueOf(c.number));
        h.name.setText(c.name);
        h.name.setTextColor(c.number == playingNumber
                ? 0xFF22C55E : 0xFFF2F6F9);
        if (c.logo == null || c.logo.isEmpty()) {
            h.logo.setVisibility(View.GONE);
        } else {
            h.logo.setVisibility(View.VISIBLE);
            App.get().images().load(c.logo, h.logo, 120);
        }
        h.root.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (listener != null) {
                    listener.onPlay(c);
                }
            }
        });
        h.root.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                // 触屏模式下滚动列表引起的焦点变化不自动换台，只有遥控器/方向键操作才触发
                if (hasFocus && !v.isInTouchMode() && listener != null) {
                    listener.onFocus(c);
                }
            }
        });
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        final View root;
        final TextView num;
        final TextView name;
        final ImageView logo;

        VH(View v) {
            super(v);
            root = v.findViewById(R.id.liveChannelRoot);
            num = v.findViewById(R.id.liveChannelNum);
            name = v.findViewById(R.id.liveChannelName);
            logo = v.findViewById(R.id.liveChannelLogo);
        }
    }
}
