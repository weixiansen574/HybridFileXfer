package top.weixiansen574.hybridfilexfer.listadapter;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

import top.weixiansen574.hybridfilexfer.EngineIpcHelper;
import top.weixiansen574.hybridfilexfer.R;
import top.weixiansen574.hybridfilexfer.aidl.IHfxEngine;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcJson;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcMethods;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2Dtos;

/**
 * Engine-IPC-backed quick path & bookmark adapter using {@code fs.quick_paths.list} and
 * {@code fs.bookmarks.remove} (zero direct local SQLite storage access in UI).
 */
public class BookmarkAdapter extends RecyclerView.Adapter<BookmarkAdapter.MyViewHolder> {
    protected final Context context;
    protected final DialogInterface dialog;
    protected final FileSelectAdapter adapter;
    protected final IHfxEngine engine;
    protected final boolean isRemote;
    protected final List<IpcV2Dtos.QuickPath> quickPaths = new ArrayList<>();

    public BookmarkAdapter(Context context,
                           DialogInterface dialog,
                           FileSelectAdapter adapter,
                           IHfxEngine engine,
                           boolean isRemote) {
        this.context = context;
        this.dialog = dialog;
        this.adapter = adapter;
        this.engine = engine;
        this.isRemote = isRemote;
        loadQuickPaths();
    }

    private void loadQuickPaths() {
        quickPaths.clear();
        if (engine == null) {
            return;
        }
        try {
            IpcV2Dtos.QuickPathsListParams params = new IpcV2Dtos.QuickPathsListParams();
            params.side = isRemote ? "remote" : "local";
            IpcV2Dtos.QuickPathsListResult res = EngineIpcHelper.unwrap(
                    engine.executeCommand(IpcMethods.FS_QUICK_PATHS_LIST, IpcJson.toJson(params)),
                    IpcV2Dtos.QuickPathsListResult.class);
            if (res != null && res.quickPaths != null) {
                for (IpcV2Dtos.QuickPath qp : res.quickPaths) {
                    if (qp != null && Boolean.TRUE.equals(qp.available) && qp.path != null) {
                        quickPaths.add(qp);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    @NonNull
    @Override
    public MyViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new MyViewHolder(LayoutInflater.from(context).inflate(R.layout.item_bookmark, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull MyViewHolder holder, int position) {
        final IpcV2Dtos.QuickPath item = quickPaths.get(position);
        holder.fileName.setText(item.path);
        holder.itemView.setOnClickListener(v -> {
            adapter.jump(item.path);
            dialog.dismiss();
        });
        if ("FAVORITE".equals(item.kind)) {
            holder.itemView.setOnLongClickListener(v -> {
                new AlertDialog.Builder(context)
                        .setTitle(R.string.confirm_delete)
                        .setMessage(context.getString(R.string.delete_the_bookmark, item.path))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.ok, (d, which) -> {
                            if (onDelete(item)) {
                                Toast.makeText(context, R.string.deleted_successfully, Toast.LENGTH_SHORT).show();
                                int idx = holder.getAdapterPosition();
                                if (idx >= 0 && idx < quickPaths.size()) {
                                    quickPaths.remove(idx);
                                    notifyItemRemoved(idx);
                                }
                            } else {
                                Toast.makeText(context, R.string.deletion_failed, Toast.LENGTH_SHORT).show();
                            }
                        })
                        .show();
                return true;
            });
        } else {
            holder.itemView.setOnLongClickListener(null);
        }
    }

    @Override
    public int getItemCount() {
        return quickPaths.size();
    }

    private boolean onDelete(IpcV2Dtos.QuickPath item) {
        if (engine == null || item == null || item.id == null) {
            return false;
        }
        try {
            IpcV2Dtos.BookmarksRemoveParams params = new IpcV2Dtos.BookmarksRemoveParams();
            params.id = item.id;
            IpcV2Dtos.BookmarksMutationResult res = EngineIpcHelper.unwrap(
                    engine.executeCommand(IpcMethods.FS_BOOKMARKS_REMOVE, IpcJson.toJson(params)),
                    IpcV2Dtos.BookmarksMutationResult.class);
            return res != null && Boolean.TRUE.equals(res.ok);
        } catch (Exception e) {
            return false;
        }
    }

    public static class MyViewHolder extends RecyclerView.ViewHolder {
        TextView fileName;

        public MyViewHolder(@NonNull View itemView) {
            super(itemView);
            fileName = itemView.findViewById(R.id.file_name);
        }
    }
}
