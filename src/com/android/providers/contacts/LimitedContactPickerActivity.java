/*
 * Copyright (C) 2026 Pelita
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.providers.contacts;

import android.content.Intent;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.content.res.AppCompatResources;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-process ContactsProvider picker for Limited Contact Access supporting single tap,
 * long-press multi-select with drag-to-select, light/dark avatars, selection shading,
 * and a sort bottom sheet.
 */
public final class LimitedContactPickerActivity extends AppCompatActivity {

    private enum SortMode {
        NAME_ASC,
        NAME_DESC,
        PHONE_FIRST,
        EMAIL_FIRST,
    }

    private static final class PickerItem {
        final long targetId;
        final long contactId;
        final String label;
        final String sublabel;
        final String dataKind;

        PickerItem(long targetId, long contactId, String label, String sublabel, String dataKind) {
            this.targetId = targetId;
            this.contactId = contactId;
            this.label = label != null ? label : "";
            this.sublabel = sublabel != null ? sublabel : "";
            this.dataKind = dataKind != null ? dataKind : "";
        }
    }

    private static final int[][] AVATAR_COLORS_LIGHT = {
            { 0xFFF8A5D8, 0xFF690049 },
            { 0xFFF6A599, 0xFF601410 },
            { 0xFFD7B4F8, 0xFF3F1B6B },
            { 0xFF81D88A, 0xFF0B4619 },
            { 0xFFF9BD0A, 0xFF543900 },
            { 0xFF78D0EC, 0xFF003B4F },
    };

    private static final int[][] AVATAR_COLORS_DARK = {
            { 0xFF8C0055, 0xFFFFD8EC },
            { 0xFF8C1D18, 0xFFFFDAD6 },
            { 0xFF5329A8, 0xFFEADDFF },
            { 0xFF0D5B26, 0xFFB7F3BF },
            { 0xFF784900, 0xFFFFDEA6 },
            { 0xFF005265, 0xFFB8EAFF },
    };

    private ContactGrants mContactGrants;
    private String mTargetPackageName;
    private int mGrantType = ContactGrants.GRANT_TYPE_CONTACT;

    private MaterialToolbar mToolbar;
    private RecyclerView mRecyclerView;
    private TextView mEmptyView;
    private ExtendedFloatingActionButton mSelectButton;

    private final List<PickerItem> mItems = new ArrayList<>();
    private final LinkedHashSet<Long> mSelectedIds = new LinkedHashSet<>();
    private boolean mSelectionMode = false;
    private SortMode mSortMode = SortMode.NAME_ASC;

    private boolean mDragSelecting = false;
    private int mDragAnchorPosition = RecyclerView.NO_POSITION;
    private int mDragLastPosition = RecyclerView.NO_POSITION;

    private PickerAdapter mAdapter;
    private final ExecutorService mPhotoExecutor = Executors.newFixedThreadPool(2);
    private final LruCache<Long, Bitmap> mPhotoCache = new LruCache<>(128);
    private final HashSet<Long> mMissingPhotos = new HashSet<>();
    private final LruCache<String, Bitmap> mInitialAvatarCache = new LruCache<>(128);

    private int mSelectableItemBgResId;
    private int mSelectedRowColor;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.limited_contact_picker_activity);

        mTargetPackageName = getIntent().getStringExtra(Intent.EXTRA_PACKAGE_NAME);
        mGrantType = getIntent().getIntExtra(
                ContactGrants.EXTRA_GRANT_TYPE, ContactGrants.GRANT_TYPE_CONTACT);
        if (TextUtils.isEmpty(mTargetPackageName)) {
            finish();
            return;
        }

        mContactGrants = new ContactGrants(
                getApplicationContext(),
                ContactsDatabaseHelper.getInstance(getApplicationContext()));

        final TypedArray attrs = obtainStyledAttributes(
                new int[] { android.R.attr.selectableItemBackground });
        mSelectableItemBgResId = attrs.getResourceId(0, 0);
        attrs.recycle();
        mSelectedRowColor = MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorSecondaryContainer,
                0x246750A4);

        mToolbar = findViewById(R.id.picker_toolbar);
        mRecyclerView = findViewById(R.id.picker_recycler_view);
        mEmptyView = findViewById(R.id.picker_empty_view);
        mSelectButton = findViewById(R.id.picker_select_button);

        setSupportActionBar(mToolbar);
        mToolbar.setNavigationOnClickListener(v -> {
            if (mSelectionMode) {
                exitSelectionMode();
            } else {
                finish();
            }
        });

        mAdapter = new PickerAdapter();
        mRecyclerView.setLayoutManager(new LinearLayoutManager(this));
        mRecyclerView.setAdapter(mAdapter);
        mRecyclerView.addOnItemTouchListener(new DragSelectTouchListener());

        mSelectButton.setOnClickListener(v -> confirmMultiSelection());

        loadItems();
        updateToolbar();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!mSelectionMode) {
            loadItems();
            updateToolbar();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mPhotoExecutor.shutdownNow();
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.limited_contact_picker_menu, menu);
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        final MenuItem sortItem = menu.findItem(R.id.action_sort_by);
        final MenuItem selectAllItem = menu.findItem(R.id.action_select_all);
        final MenuItem deselectAllItem = menu.findItem(R.id.action_deselect_all);
        if (sortItem != null) {
            sortItem.setVisible(!mItems.isEmpty());
        }
        if (selectAllItem != null) {
            selectAllItem.setVisible(mSelectionMode && !mItems.isEmpty());
        }
        if (deselectAllItem != null) {
            deselectAllItem.setVisible(mSelectionMode && !mSelectedIds.isEmpty());
        }
        return super.onPrepareOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        final int id = item.getItemId();
        if (id == R.id.action_sort_by) {
            showSortBottomSheet();
            return true;
        } else if (id == R.id.action_select_all) {
            for (PickerItem entry : mItems) {
                mSelectedIds.add(entry.targetId);
            }
            mAdapter.notifyDataSetChanged();
            updateToolbar();
            return true;
        } else if (id == R.id.action_deselect_all) {
            mSelectedIds.clear();
            mAdapter.notifyDataSetChanged();
            updateToolbar();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void loadItems() {
        final String method;
        if (mGrantType == ContactGrants.GRANT_TYPE_GROUP) {
            method = ContactGrants.CALL_LIST_GROUPS;
        } else if (mGrantType == ContactGrants.GRANT_TYPE_DATA) {
            method = ContactGrants.CALL_LIST_DATA;
        } else {
            method = ContactGrants.CALL_LIST_CONTACTS;
        }

        final Bundle result = mContactGrants.handleCall(method, null);
        mItems.clear();
        final long[] targetIds = result.getLongArray(ContactGrants.EXTRA_TARGET_IDS);
        final long[] contactIds = result.getLongArray(ContactGrants.EXTRA_CONTACT_IDS);
        final ArrayList<String> labels = result.getStringArrayList(ContactGrants.EXTRA_LABELS);
        final ArrayList<String> sublabels = result.getStringArrayList(ContactGrants.EXTRA_SUBLABELS);
        final ArrayList<String> kinds = result.getStringArrayList(ContactGrants.EXTRA_DATA_KINDS);

        if (targetIds != null && labels != null) {
            final int count = Math.min(targetIds.length, labels.size());
            for (int i = 0; i < count; i++) {
                final long cid = (contactIds != null && i < contactIds.length)
                        ? contactIds[i] : -1L;
                final String sub = (sublabels != null && i < sublabels.size())
                        ? sublabels.get(i) : "";
                final String kind = (kinds != null && i < kinds.size()) ? kinds.get(i) : "";
                mItems.add(new PickerItem(targetIds[i], cid, labels.get(i), sub, kind));
            }
        }

        applySort();
        mEmptyView.setVisibility(mItems.isEmpty() ? View.VISIBLE : View.GONE);
        mRecyclerView.setVisibility(mItems.isEmpty() ? View.GONE : View.VISIBLE);
        mAdapter.notifyDataSetChanged();
        invalidateOptionsMenu();
    }

    private void applySort() {
        final Comparator<PickerItem> byNameAsc = (a, b) -> a.label.compareToIgnoreCase(b.label);
        switch (mSortMode) {
            case NAME_DESC:
                mItems.sort(byNameAsc.reversed());
                break;
            case PHONE_FIRST:
                mItems.sort(Comparator.<PickerItem>comparingInt(
                        i -> "phone".equals(i.dataKind) ? 0 : 1).thenComparing(byNameAsc));
                break;
            case EMAIL_FIRST:
                mItems.sort(Comparator.<PickerItem>comparingInt(
                        i -> "email".equals(i.dataKind) ? 0 : 1).thenComparing(byNameAsc));
                break;
            case NAME_ASC:
            default:
                mItems.sort(byNameAsc);
                break;
        }
    }

    private void showSortBottomSheet() {
        final BottomSheetDialog dialog = new BottomSheetDialog(this);
        final View view = getLayoutInflater().inflate(R.layout.limited_contact_sort_sheet, null);
        final RadioGroup radioGroup = view.findViewById(R.id.sort_radio_group);
        final RadioButton phoneFirst = view.findViewById(R.id.sort_phone_first);
        final RadioButton emailFirst = view.findViewById(R.id.sort_email_first);

        if (mGrantType == ContactGrants.GRANT_TYPE_DATA) {
            phoneFirst.setVisibility(View.VISIBLE);
            emailFirst.setVisibility(View.VISIBLE);
        }

        final int checkedId;
        switch (mSortMode) {
            case NAME_DESC:
                checkedId = R.id.sort_name_desc;
                break;
            case PHONE_FIRST:
                checkedId = R.id.sort_phone_first;
                break;
            case EMAIL_FIRST:
                checkedId = R.id.sort_email_first;
                break;
            case NAME_ASC:
            default:
                checkedId = R.id.sort_name_asc;
                break;
        }
        radioGroup.check(checkedId);

        radioGroup.setOnCheckedChangeListener((group, id) -> {
            if (id == R.id.sort_name_desc) {
                mSortMode = SortMode.NAME_DESC;
            } else if (id == R.id.sort_phone_first) {
                mSortMode = SortMode.PHONE_FIRST;
            } else if (id == R.id.sort_email_first) {
                mSortMode = SortMode.EMAIL_FIRST;
            } else {
                mSortMode = SortMode.NAME_ASC;
            }
            applySort();
            mAdapter.notifyDataSetChanged();
            dialog.dismiss();
        });

        dialog.setContentView(view);
        dialog.show();
    }

    private void enterSelectionMode(int position) {
        if (position < 0 || position >= mItems.size()) return;
        mSelectionMode = true;
        mDragSelecting = true;
        mDragAnchorPosition = position;
        mDragLastPosition = position;
        mSelectedIds.add(mItems.get(position).targetId);
        mAdapter.notifyDataSetChanged();
        updateToolbar();
    }

    private void exitSelectionMode() {
        mSelectionMode = false;
        mDragSelecting = false;
        mDragAnchorPosition = RecyclerView.NO_POSITION;
        mDragLastPosition = RecyclerView.NO_POSITION;
        mSelectedIds.clear();
        mAdapter.notifyDataSetChanged();
        updateToolbar();
    }

    private void toggleSelection(int position) {
        if (position < 0 || position >= mItems.size()) return;
        final long id = mItems.get(position).targetId;
        if (!mSelectedIds.add(id)) {
            mSelectedIds.remove(id);
        }
        mAdapter.notifyItemChanged(position);
        updateToolbar();
    }

    private void selectRange(int startPos, int endPos) {
        final int from = Math.max(0, Math.min(startPos, endPos));
        final int to = Math.min(mItems.size() - 1, Math.max(startPos, endPos));
        for (int pos = from; pos <= to; pos++) {
            mSelectedIds.add(mItems.get(pos).targetId);
        }
        mAdapter.notifyItemRangeChanged(from, to - from + 1);
        updateToolbar();
    }

    private void updateToolbar() {
        if (mSelectionMode) {
            if (getSupportActionBar() != null) {
                getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            }
            mToolbar.setNavigationIcon(android.R.drawable.ic_menu_close_clear_cancel);
            mToolbar.setTitle(getString(
                    R.string.limited_contact_picker_selected_count, mSelectedIds.size()));
            mSelectButton.setVisibility(mSelectedIds.isEmpty() ? View.GONE : View.VISIBLE);
        } else {
            mToolbar.setNavigationIcon(null);
            if (getSupportActionBar() != null) {
                getSupportActionBar().setDisplayHomeAsUpEnabled(true);
            }
            final int titleRes;
            if (mGrantType == ContactGrants.GRANT_TYPE_GROUP) {
                titleRes = R.string.limited_contact_picker_title_groups;
            } else if (mGrantType == ContactGrants.GRANT_TYPE_DATA) {
                titleRes = R.string.limited_contact_picker_title_data;
            } else {
                titleRes = R.string.limited_contact_picker_title_contacts;
            }
            mToolbar.setTitle(titleRes);
            mSelectButton.setVisibility(View.GONE);
        }
        invalidateOptionsMenu();
    }

    private void saveAndFinish(@NonNull List<PickerItem> chosen) {
        if (!chosen.isEmpty()) {
            final long[] targetIds = new long[chosen.size()];
            final long[] contactIds = new long[chosen.size()];
            final ArrayList<String> labels = new ArrayList<>(chosen.size());
            final ArrayList<String> sublabels = new ArrayList<>(chosen.size());
            for (int i = 0; i < chosen.size(); i++) {
                final PickerItem item = chosen.get(i);
                targetIds[i] = item.targetId;
                contactIds[i] = item.contactId;
                labels.add(item.label);
                sublabels.add(item.sublabel);
            }
            final Bundle extras = new Bundle();
            extras.putString(ContactGrants.EXTRA_PACKAGE_NAME, mTargetPackageName);
            extras.putInt(ContactGrants.EXTRA_GRANT_TYPE, mGrantType);
            extras.putLongArray(ContactGrants.EXTRA_TARGET_IDS, targetIds);
            extras.putLongArray(ContactGrants.EXTRA_CONTACT_IDS, contactIds);
            extras.putStringArrayList(ContactGrants.EXTRA_LABELS, labels);
            extras.putStringArrayList(ContactGrants.EXTRA_SUBLABELS, sublabels);
            mContactGrants.handleCall(ContactGrants.CALL_ADD_GRANTS, extras);
            setResult(RESULT_OK);
        }
        finish();
    }

    private void confirmSingleSelection(@NonNull PickerItem item) {
        final List<PickerItem> single = new ArrayList<>(1);
        single.add(item);
        saveAndFinish(single);
    }

    private void confirmMultiSelection() {
        final List<PickerItem> chosen = new ArrayList<>();
        for (PickerItem item : mItems) {
            if (mSelectedIds.contains(item.targetId)) {
                chosen.add(item);
            }
        }
        saveAndFinish(chosen);
    }

    private final class DragSelectTouchListener implements RecyclerView.OnItemTouchListener {
        @Override
        public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
            if (!mDragSelecting) return false;
            handleDragEvent(rv, e);
            return e.getActionMasked() == MotionEvent.ACTION_MOVE;
        }

        @Override
        public void onTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
            handleDragEvent(rv, e);
        }

        @Override
        public void onRequestDisallowInterceptTouchEvent(boolean disallowIntercept) {}

        private void handleDragEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
            final int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_MOVE) {
                final View child = rv.findChildViewUnder(e.getX(), e.getY());
                if (child == null) return;
                final int pos = rv.getChildAdapterPosition(child);
                if (pos != RecyclerView.NO_POSITION && pos != mDragLastPosition) {
                    mDragLastPosition = pos;
                    selectRange(mDragAnchorPosition, pos);
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mDragSelecting = false;
                mDragAnchorPosition = RecyclerView.NO_POSITION;
                mDragLastPosition = RecyclerView.NO_POSITION;
            }
        }
    }

    private final class PickerAdapter extends RecyclerView.Adapter<PickerAdapter.ViewHolder> {

        final class ViewHolder extends RecyclerView.ViewHolder {
            final ImageView avatar;
            final CheckBox checkbox;
            final TextView title;
            final TextView subtitle;
            long boundContactId = -1L;

            ViewHolder(@NonNull View view) {
                super(view);
                avatar = view.findViewById(R.id.picker_item_avatar);
                checkbox = view.findViewById(R.id.picker_item_checkbox);
                title = view.findViewById(R.id.picker_item_title);
                subtitle = view.findViewById(R.id.picker_item_subtitle);
            }
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            final View view = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.limited_contact_picker_item, parent, false);
            return new ViewHolder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            final PickerItem item = mItems.get(position);
            final String primaryText = !TextUtils.isEmpty(item.label) ? item.label : item.sublabel;
            holder.title.setText(primaryText);
            if (!TextUtils.isEmpty(item.sublabel) && !item.sublabel.equals(primaryText)) {
                holder.subtitle.setText(item.sublabel);
                holder.subtitle.setVisibility(View.VISIBLE);
            } else {
                holder.subtitle.setVisibility(View.GONE);
            }

            final boolean isSelected = mSelectedIds.contains(item.targetId);
            if (mSelectionMode) {
                holder.avatar.setVisibility(View.GONE);
                holder.checkbox.setVisibility(View.VISIBLE);
                holder.checkbox.setChecked(isSelected);
            } else {
                holder.checkbox.setVisibility(View.GONE);
                holder.avatar.setVisibility(View.VISIBLE);
                bindAvatar(holder, item);
            }

            if (mSelectionMode && isSelected) {
                holder.itemView.setBackgroundColor(mSelectedRowColor);
            } else {
                holder.itemView.setBackgroundResource(mSelectableItemBgResId);
            }

            holder.itemView.setOnClickListener(v -> {
                final int adapterPos = holder.getBindingAdapterPosition();
                if (adapterPos == RecyclerView.NO_POSITION) return;
                if (mSelectionMode) {
                    toggleSelection(adapterPos);
                } else {
                    confirmSingleSelection(mItems.get(adapterPos));
                }
            });

            holder.itemView.setOnLongClickListener(v -> {
                final int adapterPos = holder.getBindingAdapterPosition();
                if (adapterPos == RecyclerView.NO_POSITION) return false;
                if (!mSelectionMode) {
                    enterSelectionMode(adapterPos);
                } else {
                    mDragSelecting = true;
                    mDragAnchorPosition = adapterPos;
                    mDragLastPosition = adapterPos;
                    toggleSelection(adapterPos);
                }
                return true;
            });
        }

        private void bindAvatar(@NonNull ViewHolder holder, @NonNull PickerItem item) {
            final long contactId = item.contactId;
            holder.boundContactId = contactId;

            final Bitmap cachedPhoto = contactId >= 0 ? mPhotoCache.get(contactId) : null;
            if (cachedPhoto != null) {
                holder.avatar.setImageBitmap(cachedPhoto);
                return;
            }

            holder.avatar.setImageBitmap(getOrCreateInitialAvatar(item.label));
            if (contactId < 0 || mMissingPhotos.contains(contactId)) {
                return;
            }

            mPhotoExecutor.execute(() -> {
                final Bundle req = new Bundle();
                req.putLong(ContactGrants.EXTRA_CONTACT_ID, contactId);
                final Bundle res = mContactGrants.handleCall(ContactGrants.CALL_GET_PHOTO, req);
                final byte[] bytes = res.getByteArray(ContactGrants.EXTRA_PHOTO_BYTES);
                final Bitmap decoded;
                if (bytes != null && bytes.length > 0) {
                    final Bitmap raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    decoded = raw != null ? toCircularBitmap(raw) : null;
                } else {
                    decoded = null;
                }
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (decoded != null) {
                        mPhotoCache.put(contactId, decoded);
                        if (holder.boundContactId == contactId && !mSelectionMode) {
                            holder.avatar.setImageBitmap(decoded);
                        }
                    } else {
                        mMissingPhotos.add(contactId);
                    }
                });
            });
        }

        @Override
        public int getItemCount() {
            return mItems.size();
        }
    }

    @NonNull
    private Bitmap getOrCreateInitialAvatar(@NonNull String label) {
        final String trimmed = label.trim();
        String initial = null;
        for (int i = 0; i < trimmed.length(); i++) {
            final char c = trimmed.charAt(i);
            if (Character.isLetter(c)) {
                initial = String.valueOf(Character.toUpperCase(c));
                break;
            }
        }
        final boolean isNightMode =
                (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                        == Configuration.UI_MODE_NIGHT_YES;
        final int[][] palette = isNightMode ? AVATAR_COLORS_DARK : AVATAR_COLORS_LIGHT;
        final int[] colorPair = palette[Math.abs(trimmed.hashCode()) % palette.length];
        final int bgColor = colorPair[0];
        final int fgColor = colorPair[1];
        final String cacheKey = (initial != null ? initial : "PERSON") + ":" + bgColor + ":" + fgColor;
        final Bitmap cached = mInitialAvatarCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        final int sizePx = Math.max(40, (int) (40 * getResources().getDisplayMetrics().density));
        final Bitmap bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        final Canvas canvas = new Canvas(bitmap);

        final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setColor(bgColor);

        if (initial != null) {
            canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, bgPaint);
            final Paint fgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            fgPaint.setColor(fgColor);
            fgPaint.setTextSize(sizePx * 0.48f);
            fgPaint.setTextAlign(Paint.Align.CENTER);
            final Rect bounds = new Rect();
            fgPaint.getTextBounds(initial, 0, initial.length(), bounds);
            canvas.drawText(initial, sizePx / 2f, sizePx / 2f - bounds.exactCenterY(), fgPaint);
        } else {
            canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f - 1f, bgPaint);
            final Drawable icon = AppCompatResources.getDrawable(
                    this, R.drawable.ic_limited_contact_account_circle);
            if (icon != null) {
                final Drawable mutated = icon.mutate();
                mutated.setTint(fgColor);
                mutated.setBounds(0, 0, sizePx, sizePx);
                mutated.draw(canvas);
            }
        }

        mInitialAvatarCache.put(cacheKey, bitmap);
        return bitmap;
    }

    @NonNull
    private static Bitmap toCircularBitmap(@NonNull Bitmap source) {
        final int size = Math.min(source.getWidth(), source.getHeight());
        final Bitmap output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        final Canvas canvas = new Canvas(output);
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float radius = size / 2f;
        canvas.drawCircle(radius, radius, radius, paint);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
        final int left = (source.getWidth() - size) / 2;
        final int top = (source.getHeight() - size) / 2;
        canvas.drawBitmap(source, new Rect(left, top, left + size, top + size),
                new Rect(0, 0, size, size), paint);
        return output;
    }
}
