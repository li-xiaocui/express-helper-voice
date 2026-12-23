package com.express.helper;

public class TextNode {
    public final String text;
    public final int left, top, right, bottom;
    public final String className;
    public final int depth;

    public TextNode(String text, int left, int top, int right, int bottom, String className, int depth) {
        this.text = text;
        this.left = left;
        this.top = top;
        this.right = right;
        this.bottom = bottom;
        this.className = className == null ? "" : className;
        this.depth = depth;
    }
}
