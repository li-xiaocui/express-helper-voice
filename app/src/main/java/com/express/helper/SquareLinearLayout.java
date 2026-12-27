package com.express.helper;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.LinearLayout;

/** v2.01：宽度决定高度的正方形布局容器（首页两个大按钮用）。 */
public class SquareLinearLayout extends LinearLayout {
    public SquareLinearLayout(Context context) { super(context); }
    public SquareLinearLayout(Context context, AttributeSet attrs) { super(context, attrs); }
    public SquareLinearLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        int w = getMeasuredWidth();
        setMeasuredDimension(w, w);
    }
}
