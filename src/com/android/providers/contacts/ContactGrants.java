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

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.GroupMembership;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.Photo;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.ArraySet;
import android.util.Log;

import android.annotation.NonNull;
import android.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Manages per-package Limited Contact Access grants (contacts, groups, and phone/email data),
 * enforces scoped read filtering with account/photo redaction, and serves picker listings.
 */
public final class ContactGrants {
    private static final String TAG = "ContactGrants";

    private static final String TABLE_NAME = "contact_grants";
    private static final String COL_ID = "_id";
    private static final String COL_OWNER_PACKAGE_NAME = "owner_package_name";
    private static final String COL_GRANT_TYPE = "grant_type";
    private static final String COL_TARGET_ID = "target_id";
    private static final String COL_CONTACT_ID = "contact_id";
    private static final String COL_LABEL = "label";
    private static final String COL_SUBLABEL = "sublabel";

    public static final int GRANT_TYPE_CONTACT = 0;
    public static final int GRANT_TYPE_GROUP = 1;
    public static final int GRANT_TYPE_DATA = 2;

    public static final String SETTING_LIMITED_CONTACT_PACKAGES =
            "limited_contact_access_packages";

    public static final String CALL_GET_GRANTS = "limited_contact_get_grants";
    public static final String CALL_ADD_GRANTS = "limited_contact_add_grants";
    public static final String CALL_REMOVE_GRANT = "limited_contact_remove_grant";
    public static final String CALL_CLEAR_GRANTS = "limited_contact_clear_grants";
    public static final String CALL_LIST_CONTACTS = "limited_contact_list_contacts";
    public static final String CALL_LIST_GROUPS = "limited_contact_list_groups";
    public static final String CALL_LIST_DATA = "limited_contact_list_data";
    public static final String CALL_GET_PHOTO = "limited_contact_get_photo";

    public static final String EXTRA_PACKAGE_NAME = "package_name";
    public static final String EXTRA_GRANT_TYPE = "grant_type";
    public static final String EXTRA_TARGET_ID = "target_id";
    public static final String EXTRA_CONTACT_ID = "contact_id";
    public static final String EXTRA_PHOTO_BYTES = "photo_bytes";
    public static final String EXTRA_TARGET_IDS = "target_ids";
    public static final String EXTRA_CONTACT_IDS = "contact_ids";
    public static final String EXTRA_TYPES = "types";
    public static final String EXTRA_LABELS = "labels";
    public static final String EXTRA_SUBLABELS = "sublabels";
    public static final String EXTRA_DATA_KINDS = "data_kinds";
    public static final String EXTRA_SUCCESS = "success";

    private static final Set<String> REDACTED_COLUMNS = new ArraySet<>(List.of(
            ContactsContract.RawContacts.ACCOUNT_NAME,
            ContactsContract.RawContacts.ACCOUNT_TYPE,
            ContactsContract.RawContacts.DATA_SET,
            "account_type_and_data_set",
            ContactsContract.Contacts.PHOTO_ID,
            ContactsContract.Contacts.PHOTO_FILE_ID,
            ContactsContract.Contacts.PHOTO_URI,
            ContactsContract.Contacts.PHOTO_THUMBNAIL_URI
    ));

    private static final class ResolvedScopes {
        final ArraySet<Long> fullContactIds = new ArraySet<>();
        final ArraySet<Long> dataOnlyContactIds = new ArraySet<>();
        final ArraySet<Long> dataIds = new ArraySet<>();
        final ArraySet<Long> groupIds = new ArraySet<>();

        boolean isEmpty() {
            return fullContactIds.isEmpty() && dataOnlyContactIds.isEmpty() && groupIds.isEmpty();
        }
    }

    private final Context mContext;
    private final ContactsDatabaseHelper mDbHelper;
    private final Object mLock = new Object();
    private volatile boolean mTableEnsured = false;
    private ArraySet<String> mEnabledPackages = null;

    public ContactGrants(@NonNull Context context, @NonNull ContactsDatabaseHelper dbHelper) {
        mContext = context;
        mDbHelper = dbHelper;

        final ContentResolver cr = context.getContentResolver();
        final Uri uri = Settings.Secure.getUriFor(SETTING_LIMITED_CONTACT_PACKAGES);
        cr.registerContentObserver(uri, false,
                new ContentObserver(new Handler(Looper.getMainLooper())) {
                    @Override
                    public void onChange(boolean selfChange) {
                        synchronized (mLock) {
                            mEnabledPackages = null;
                        }
                    }
                });
    }

    private void ensureTable(@NonNull SQLiteDatabase db) {
        if (mTableEnsured) {
            return;
        }
        synchronized (mLock) {
            if (mTableEnsured) {
                return;
            }
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                    + COL_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + COL_OWNER_PACKAGE_NAME + " TEXT NOT NULL, "
                    + COL_GRANT_TYPE + " INTEGER NOT NULL, "
                    + COL_TARGET_ID + " INTEGER NOT NULL, "
                    + COL_CONTACT_ID + " INTEGER NOT NULL, "
                    + COL_LABEL + " TEXT NOT NULL, "
                    + COL_SUBLABEL + " TEXT, "
                    + "UNIQUE(" + COL_OWNER_PACKAGE_NAME + ", "
                    + COL_GRANT_TYPE + ", " + COL_TARGET_ID + ") ON CONFLICT REPLACE)");
            mTableEnsured = true;
        }
    }

    public boolean isLimitedContactEnabled(@Nullable String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return false;
        }
        synchronized (mLock) {
            if (mEnabledPackages != null) {
                return mEnabledPackages.contains(packageName);
            }
        }
        final ArraySet<String> loaded = new ArraySet<>();
        final long token = Binder.clearCallingIdentity();
        try {
            final String raw = Settings.Secure.getString(
                    mContext.getContentResolver(), SETTING_LIMITED_CONTACT_PACKAGES);
            if (!TextUtils.isEmpty(raw)) {
                for (String pkg : raw.split(":")) {
                    if (!TextUtils.isEmpty(pkg)) {
                        loaded.add(pkg);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to read limited contact packages", e);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        synchronized (mLock) {
            mEnabledPackages = loaded;
            return loaded.contains(packageName);
        }
    }

    public boolean isSupportedCall(@NonNull String method) {
        return CALL_GET_GRANTS.equals(method)
                || CALL_ADD_GRANTS.equals(method)
                || CALL_REMOVE_GRANT.equals(method)
                || CALL_CLEAR_GRANTS.equals(method)
                || CALL_LIST_CONTACTS.equals(method)
                || CALL_LIST_GROUPS.equals(method)
                || CALL_LIST_DATA.equals(method)
                || CALL_GET_PHOTO.equals(method);
    }

    @NonNull
    public Bundle handleCall(@NonNull String method, @Nullable Bundle extras) {
        enforceCallerAllowed();
        switch (method) {
            case CALL_GET_GRANTS:
                return handleGetGrants(extras);
            case CALL_ADD_GRANTS:
                return handleAddGrants(extras);
            case CALL_REMOVE_GRANT:
                return handleRemoveGrant(extras);
            case CALL_CLEAR_GRANTS:
                return handleClearGrants(extras);
            case CALL_LIST_CONTACTS:
                return handleListContacts();
            case CALL_LIST_GROUPS:
                return handleListGroups();
            case CALL_LIST_DATA:
                return handleListData();
            case CALL_GET_PHOTO:
                return handleGetPhoto(extras);
            default:
                final Bundle empty = new Bundle();
                empty.putBoolean(EXTRA_SUCCESS, false);
                return empty;
        }
    }

    private void enforceCallerAllowed() {
        final int callingUid = Binder.getCallingUid();
        if (callingUid == Process.SYSTEM_UID || callingUid == Process.myUid()) {
            return;
        }
        if (mContext.checkCallingPermission(Manifest.permission.GRANT_RUNTIME_PERMISSIONS)
                == PackageManager.PERMISSION_GRANTED
                || mContext.checkCallingPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        throw new SecurityException("Caller uid " + callingUid
                + " is not allowed to manage limited contact access");
    }

    @NonNull
    private Bundle handleGetGrants(@Nullable Bundle extras) {
        final Bundle result = new Bundle();
        final String packageName = extras != null ? extras.getString(EXTRA_PACKAGE_NAME) : null;
        if (TextUtils.isEmpty(packageName)) {
            result.putBoolean(EXTRA_SUCCESS, false);
            return result;
        }
        final SQLiteDatabase db = mDbHelper.getWritableDatabase();
        ensureTable(db);

        final ArrayList<Long> targetIds = new ArrayList<>();
        final ArrayList<Long> contactIds = new ArrayList<>();
        final ArrayList<Integer> types = new ArrayList<>();
        final ArrayList<String> labels = new ArrayList<>();
        final ArrayList<String> sublabels = new ArrayList<>();

        try (Cursor c = db.query(
                TABLE_NAME,
                new String[] { COL_GRANT_TYPE, COL_TARGET_ID, COL_CONTACT_ID,
                        COL_LABEL, COL_SUBLABEL },
                COL_OWNER_PACKAGE_NAME + " = ?",
                new String[] { packageName },
                null, null, COL_GRANT_TYPE + " ASC, " + COL_LABEL + " COLLATE NOCASE ASC")) {
            while (c.moveToNext()) {
                types.add(c.getInt(0));
                targetIds.add(c.getLong(1));
                contactIds.add(c.getLong(2));
                labels.add(c.getString(3));
                sublabels.add(c.isNull(4) ? "" : c.getString(4));
            }
        }

        result.putIntArray(EXTRA_TYPES, toIntArray(types));
        result.putLongArray(EXTRA_TARGET_IDS, toLongArray(targetIds));
        result.putLongArray(EXTRA_CONTACT_IDS, toLongArray(contactIds));
        result.putStringArrayList(EXTRA_LABELS, labels);
        result.putStringArrayList(EXTRA_SUBLABELS, sublabels);
        result.putBoolean(EXTRA_SUCCESS, true);
        return result;
    }

    @NonNull
    private Bundle handleAddGrants(@Nullable Bundle extras) {
        final Bundle result = new Bundle();
        if (extras == null) {
            result.putBoolean(EXTRA_SUCCESS, false);
            return result;
        }
        final String packageName = extras.getString(EXTRA_PACKAGE_NAME);
        final int grantType = extras.getInt(EXTRA_GRANT_TYPE, GRANT_TYPE_CONTACT);
        final long[] targetIds = extras.getLongArray(EXTRA_TARGET_IDS);
        final long[] contactIds = extras.getLongArray(EXTRA_CONTACT_IDS);
        final ArrayList<String> labels = extras.getStringArrayList(EXTRA_LABELS);
        final ArrayList<String> sublabels = extras.getStringArrayList(EXTRA_SUBLABELS);

        if (TextUtils.isEmpty(packageName) || targetIds == null || labels == null) {
            result.putBoolean(EXTRA_SUCCESS, false);
            return result;
        }

        final SQLiteDatabase db = mDbHelper.getWritableDatabase();
        ensureTable(db);
        db.beginTransaction();
        try {
            final int count = Math.min(targetIds.length, labels.size());
            for (int i = 0; i < count; i++) {
                final ContentValues cv = new ContentValues(6);
                cv.put(COL_OWNER_PACKAGE_NAME, packageName);
                cv.put(COL_GRANT_TYPE, grantType);
                cv.put(COL_TARGET_ID, targetIds[i]);
                cv.put(COL_CONTACT_ID,
                        (contactIds != null && i < contactIds.length) ? contactIds[i] : -1L);
                cv.put(COL_LABEL, labels.get(i) != null ? labels.get(i) : "");
                cv.put(COL_SUBLABEL,
                        (sublabels != null && i < sublabels.size()) ? sublabels.get(i) : "");
                db.insertWithOnConflict(TABLE_NAME, null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }

        result.putBoolean(EXTRA_SUCCESS, true);
        return result;
    }

    @NonNull
    private Bundle handleRemoveGrant(@Nullable Bundle extras) {
        final Bundle result = new Bundle();
        if (extras == null) {
            result.putBoolean(EXTRA_SUCCESS, false);
            return result;
        }
        final String packageName = extras.getString(EXTRA_PACKAGE_NAME);
        final int grantType = extras.getInt(EXTRA_GRANT_TYPE, -1);
        final long targetId = extras.getLong(EXTRA_TARGET_ID, -1L);
        if (TextUtils.isEmpty(packageName) || grantType < 0 || targetId < 0) {
            result.putBoolean(EXTRA_SUCCESS, false);
            return result;
        }
        final SQLiteDatabase db = mDbHelper.getWritableDatabase();
        ensureTable(db);
        db.delete(TABLE_NAME,
                COL_OWNER_PACKAGE_NAME + " = ? AND " + COL_GRANT_TYPE + " = ? AND "
                        + COL_TARGET_ID + " = ?",
                new String[] { packageName, String.valueOf(grantType), String.valueOf(targetId) });
        result.putBoolean(EXTRA_SUCCESS, true);
        return result;
    }

    @NonNull
    private Bundle handleClearGrants(@Nullable Bundle extras) {
        final Bundle result = new Bundle();
        final String packageName = extras != null ? extras.getString(EXTRA_PACKAGE_NAME) : null;
        if (TextUtils.isEmpty(packageName)) {
            result.putBoolean(EXTRA_SUCCESS, false);
            return result;
        }
        final SQLiteDatabase db = mDbHelper.getWritableDatabase();
        ensureTable(db);
        db.delete(TABLE_NAME, COL_OWNER_PACKAGE_NAME + " = ?", new String[] { packageName });
        result.putBoolean(EXTRA_SUCCESS, true);
        return result;
    }

    @NonNull
    private Bundle handleListContacts() {
        final SQLiteDatabase db = mDbHelper.getReadableDatabase();
        final ArrayList<Long> ids = new ArrayList<>();
        final ArrayList<String> labels = new ArrayList<>();

        try (Cursor c = db.rawQuery(
                "SELECT c._id, COALESCE(NULLIF(r.display_name, ''), "
                        + "(SELECT d.data1 FROM data d "
                        + "JOIN raw_contacts r2 ON d.raw_contact_id = r2._id "
                        + "JOIN mimetypes m ON d.mimetype_id = m._id "
                        + "WHERE r2.contact_id = c._id AND r2.deleted = 0 "
                        + "AND m.mimetype IN (?, ?) "
                        + "AND d.data1 IS NOT NULL AND d.data1 != '' LIMIT 1), '') "
                        + "FROM contacts c "
                        + "JOIN raw_contacts r ON c.name_raw_contact_id = r._id "
                        + "WHERE r.deleted = 0 "
                        + "ORDER BY r.display_name COLLATE NOCASE ASC",
                new String[] { Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE })) {
            while (c.moveToNext()) {
                final String label = c.getString(1);
                if (!TextUtils.isEmpty(label)) {
                    ids.add(c.getLong(0));
                    labels.add(label);
                }
            }
        }

        final Bundle result = new Bundle();
        result.putLongArray(EXTRA_TARGET_IDS, toLongArray(ids));
        result.putLongArray(EXTRA_CONTACT_IDS, toLongArray(ids));
        result.putStringArrayList(EXTRA_LABELS, labels);
        result.putBoolean(EXTRA_SUCCESS, true);
        return result;
    }

    @NonNull
    private Bundle handleListGroups() {
        final SQLiteDatabase db = mDbHelper.getReadableDatabase();
        final ArrayList<Long> ids = new ArrayList<>();
        final ArrayList<String> labels = new ArrayList<>();

        try (Cursor c = db.rawQuery(
                "SELECT _id, title FROM groups "
                        + "WHERE deleted = 0 AND title IS NOT NULL AND title != '' "
                        + "ORDER BY title COLLATE NOCASE ASC",
                null)) {
            while (c.moveToNext()) {
                final String label = c.getString(1);
                if (!TextUtils.isEmpty(label)) {
                    ids.add(c.getLong(0));
                    labels.add(label);
                }
            }
        }

        final Bundle result = new Bundle();
        result.putLongArray(EXTRA_TARGET_IDS, toLongArray(ids));
        result.putStringArrayList(EXTRA_LABELS, labels);
        result.putBoolean(EXTRA_SUCCESS, true);
        return result;
    }

    @NonNull
    private Bundle handleListData() {
        final SQLiteDatabase db = mDbHelper.getReadableDatabase();
        final ArrayList<Long> dataIds = new ArrayList<>();
        final ArrayList<Long> contactIds = new ArrayList<>();
        final ArrayList<String> labels = new ArrayList<>();
        final ArrayList<String> sublabels = new ArrayList<>();
        final ArrayList<String> kinds = new ArrayList<>();

        try (Cursor c = db.rawQuery(
                "SELECT d._id, r.contact_id, r.display_name, d.data1, m.mimetype "
                        + "FROM data d "
                        + "JOIN raw_contacts r ON d.raw_contact_id = r._id "
                        + "JOIN mimetypes m ON d.mimetype_id = m._id "
                        + "WHERE r.deleted = 0 "
                        + "AND m.mimetype IN (?, ?) "
                        + "AND d.data1 IS NOT NULL AND d.data1 != '' "
                        + "ORDER BY r.display_name COLLATE NOCASE ASC, d.data1 ASC",
                new String[] { Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE })) {
            while (c.moveToNext()) {
                dataIds.add(c.getLong(0));
                contactIds.add(c.getLong(1));
                final String name = c.getString(2);
                final String value = c.getString(3);
                if (TextUtils.isEmpty(name) || name.equals(value)) {
                    labels.add(value);
                    sublabels.add("");
                } else {
                    labels.add(name);
                    sublabels.add(value);
                }
                kinds.add(Phone.CONTENT_ITEM_TYPE.equals(c.getString(4)) ? "phone" : "email");
            }
        }

        final Bundle result = new Bundle();
        result.putLongArray(EXTRA_TARGET_IDS, toLongArray(dataIds));
        result.putLongArray(EXTRA_CONTACT_IDS, toLongArray(contactIds));
        result.putStringArrayList(EXTRA_LABELS, labels);
        result.putStringArrayList(EXTRA_SUBLABELS, sublabels);
        result.putStringArrayList(EXTRA_DATA_KINDS, kinds);
        result.putBoolean(EXTRA_SUCCESS, true);
        return result;
    }

    @NonNull
    private Bundle handleGetPhoto(@Nullable Bundle extras) {
        final Bundle result = new Bundle();
        final long contactId = extras != null ? extras.getLong(EXTRA_CONTACT_ID, -1L) : -1L;
        if (contactId < 0) {
            result.putBoolean(EXTRA_SUCCESS, false);
            return result;
        }
        final SQLiteDatabase db = mDbHelper.getReadableDatabase();
        byte[] photoBytes = null;
        try (Cursor c = db.rawQuery(
                "SELECT d.data15 FROM data d "
                        + "JOIN raw_contacts r ON d.raw_contact_id = r._id "
                        + "JOIN mimetypes m ON d.mimetype_id = m._id "
                        + "WHERE r.deleted = 0 AND r.contact_id = ? "
                        + "AND m.mimetype = ? AND d.data15 IS NOT NULL LIMIT 1",
                new String[] { String.valueOf(contactId), Photo.CONTENT_ITEM_TYPE })) {
            if (c.moveToFirst()) {
                photoBytes = c.getBlob(0);
            }
        }
        if (photoBytes != null && photoBytes.length > 0) {
            result.putByteArray(EXTRA_PHOTO_BYTES, photoBytes);
            result.putBoolean(EXTRA_SUCCESS, true);
        } else {
            result.putBoolean(EXTRA_SUCCESS, false);
        }
        return result;
    }

    @NonNull
    public Cursor filterCursorForScopedPackage(
            @NonNull String packageName,
            @NonNull Uri uri,
            @Nullable String[] requestedProjection,
            @Nullable Cursor rawCursor) {
        final ResolvedScopes scopes = resolveScopes(packageName);
        if (rawCursor == null) {
            return new MatrixCursor(requestedProjection != null
                    ? requestedProjection : new String[0]);
        }
        try {
            final String[] rawColumns = rawCursor.getColumnNames();
            final String[] outColumns;
            final int[] outColumnIndices;
            if (requestedProjection != null && requestedProjection.length > 0) {
                outColumns = requestedProjection;
                outColumnIndices = new int[requestedProjection.length];
                for (int i = 0; i < requestedProjection.length; i++) {
                    outColumnIndices[i] = rawCursor.getColumnIndex(requestedProjection[i]);
                }
            } else {
                outColumns = rawColumns;
                outColumnIndices = new int[rawColumns.length];
                for (int i = 0; i < rawColumns.length; i++) {
                    outColumnIndices[i] = i;
                }
            }
            final MatrixCursor out = new MatrixCursor(outColumns);
            if (scopes.isEmpty()) {
                return out;
            }

            final int colId = rawCursor.getColumnIndex("_id");
            final int colContactId = rawCursor.getColumnIndex("contact_id");
            final int colDataId = rawCursor.getColumnIndex("data_id");
            final int colMimetype = rawCursor.getColumnIndex("mimetype");
            final String uriPath = uri.getPath() != null ? uri.getPath() : "";
            final boolean isGroupsUri = uriPath.contains("/groups");
            final boolean isDataUri = colMimetype >= 0
                    || uriPath.contains("/data")
                    || uriPath.contains("/entities");

            while (rawCursor.moveToNext()) {
                if (!isRowAllowed(rawCursor, scopes, isGroupsUri, isDataUri,
                        colId, colContactId, colDataId, colMimetype)) {
                    continue;
                }
                final Object[] row = new Object[outColumns.length];
                for (int i = 0; i < outColumns.length; i++) {
                    final int srcIdx = outColumnIndices[i];
                    if (srcIdx < 0 || REDACTED_COLUMNS.contains(outColumns[i])) {
                        row[i] = null;
                        continue;
                    }
                    switch (rawCursor.getType(srcIdx)) {
                        case Cursor.FIELD_TYPE_INTEGER:
                            row[i] = rawCursor.getLong(srcIdx);
                            break;
                        case Cursor.FIELD_TYPE_FLOAT:
                            row[i] = rawCursor.getDouble(srcIdx);
                            break;
                        case Cursor.FIELD_TYPE_STRING:
                            row[i] = rawCursor.getString(srcIdx);
                            break;
                        case Cursor.FIELD_TYPE_BLOB:
                            row[i] = rawCursor.getBlob(srcIdx);
                            break;
                        default:
                            row[i] = null;
                            break;
                    }
                }
                out.addRow(row);
            }
            return out;
        } finally {
            rawCursor.close();
        }
    }

    private boolean isRowAllowed(
            @NonNull Cursor c,
            @NonNull ResolvedScopes scopes,
            boolean isGroupsUri,
            boolean isDataUri,
            int colId,
            int colContactId,
            int colDataId,
            int colMimetype) {
        if (isGroupsUri) {
            return colId >= 0 && !c.isNull(colId) && scopes.groupIds.contains(c.getLong(colId));
        }

        final String mimetype = (colMimetype >= 0 && !c.isNull(colMimetype))
                ? c.getString(colMimetype) : null;
        if (Photo.CONTENT_ITEM_TYPE.equals(mimetype)) {
            return false;
        }

        final long contactId = (colContactId >= 0 && !c.isNull(colContactId))
                ? c.getLong(colContactId)
                : (!isDataUri && colId >= 0 && !c.isNull(colId) ? c.getLong(colId) : -1L);

        if (contactId >= 0 && scopes.fullContactIds.contains(contactId)) {
            return true;
        }

        if (isDataUri) {
            final long dataRowId = (colDataId >= 0 && !c.isNull(colDataId))
                    ? c.getLong(colDataId)
                    : (colId >= 0 && !c.isNull(colId) ? c.getLong(colId) : -1L);
            if (dataRowId >= 0 && scopes.dataIds.contains(dataRowId)) {
                return true;
            }
            return contactId >= 0
                    && scopes.dataOnlyContactIds.contains(contactId)
                    && StructuredName.CONTENT_ITEM_TYPE.equals(mimetype);
        }

        return contactId >= 0 && scopes.dataOnlyContactIds.contains(contactId);
    }

    @NonNull
    private ResolvedScopes resolveScopes(@NonNull String packageName) {
        final ResolvedScopes scopes = new ResolvedScopes();
        final SQLiteDatabase db = mDbHelper.getWritableDatabase();
        ensureTable(db);

        try (Cursor c = db.query(
                TABLE_NAME,
                new String[] { COL_GRANT_TYPE, COL_TARGET_ID, COL_CONTACT_ID },
                COL_OWNER_PACKAGE_NAME + " = ?",
                new String[] { packageName },
                null, null, null)) {
            while (c.moveToNext()) {
                final int type = c.getInt(0);
                final long targetId = c.getLong(1);
                final long contactId = c.getLong(2);
                if (type == GRANT_TYPE_CONTACT) {
                    scopes.fullContactIds.add(targetId);
                } else if (type == GRANT_TYPE_GROUP) {
                    scopes.groupIds.add(targetId);
                } else if (type == GRANT_TYPE_DATA) {
                    scopes.dataIds.add(targetId);
                    if (contactId >= 0) {
                        scopes.dataOnlyContactIds.add(contactId);
                    }
                }
            }
        }

        if (!scopes.groupIds.isEmpty()) {
            final StringBuilder placeholders = new StringBuilder();
            final String[] args = new String[scopes.groupIds.size() + 1];
            args[0] = GroupMembership.CONTENT_ITEM_TYPE;
            int idx = 1;
            for (Long gid : scopes.groupIds) {
                if (idx > 1) placeholders.append(',');
                placeholders.append('?');
                args[idx++] = String.valueOf(gid);
            }
            try (Cursor c = db.rawQuery(
                    "SELECT DISTINCT r.contact_id FROM data d "
                            + "JOIN raw_contacts r ON d.raw_contact_id = r._id "
                            + "JOIN mimetypes m ON d.mimetype_id = m._id "
                            + "WHERE r.deleted = 0 AND m.mimetype = ? "
                            + "AND d.data1 IN (" + placeholders + ")",
                    args)) {
                while (c.moveToNext()) {
                    scopes.fullContactIds.add(c.getLong(0));
                }
            }
        }

        return scopes;
    }

    private static int[] toIntArray(@NonNull List<Integer> list) {
        final int[] arr = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            arr[i] = list.get(i);
        }
        return arr;
    }

    private static long[] toLongArray(@NonNull List<Long> list) {
        final long[] arr = new long[list.size()];
        for (int i = 0; i < list.size(); i++) {
            arr[i] = list.get(i);
        }
        return arr;
    }
}
