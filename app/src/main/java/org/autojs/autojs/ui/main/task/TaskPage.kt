@file:OptIn(ExperimentalMaterial3Api::class)

package org.autojs.autojs.ui.main.task

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.autojs.autojs.ui.compose.widget.MyIcon

data class GroupItem(
    val isExpanded: Boolean,
    val taskGroup: TaskGroup,
)

@Composable
fun TaskPage() {
    val context = LocalContext.current
    val vm = viewModel<TaskViewModel>()
    val itemList = remember {
        mutableStateListOf<GroupItem>().apply {
            addAll(vm.taskGroups.map { GroupItem(true, it) })
        }
    }
    Column(modifier = Modifier.fillMaxSize()) {


        itemList.forEachIndexed { index, item ->
            ElevatedCard(modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                onClick = { itemList[index] = item.copy(isExpanded = !item.isExpanded) }) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row {
                        Text(
                            text = item.taskGroup.title,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium
                        )
                        MyIcon(imageVector = Icons.Default.ArrowDropDown, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    AnimatedVisibility(visible = item.isExpanded) {
                        // 必须先把 childList 快照成普通 List 再交给 Compose。
                        //
                        // childList 是 TaskGroup 内部的 mutableStateListOf（SnapshotStateList），
                        // 会随脚本运行状态实时增删：脚本启动 addTask、结束 removeTask、
                        // 进出排队也会改 pendingTaskGroup。而 Compose 的 itemsIndexed(List)
                        // 内部是 items(list.size) { i -> content(i, list[i]) }，size 与
                        // 元素访问是两次独立读取。若两次之间脚本事件把列表改小了，
                        // list[i] 就抛 IndexOutOfBoundsException。
                        //
                        // 实测崩溃（Android 10 / 米 Max 3）：
                        //   IndexOutOfBoundsException: index: 1, size: 1
                        //     at SnapshotStateList.get(SnapshotStateList.kt:72)
                        //     at TaskPageKt$TaskPage$1$1$2$1$2$1.invoke(LazyDsl.kt:181)
                        // 崩在"第 2 项还在、列表已缩到 1 项"的瞬间，正是这个竞态。
                        // 当时该机在跑 NOA 打卡脚本（会持续增删任务），
                        // 且刚通过 VNC 连接点亮屏幕，故推测是亮屏触发的重组撞上了列表变更；
                        // 但这一点没有直接证据，不必当作结论——无论如何，
                        // 只要重组期间列表被改就必崩，与具体触发者是 VNC 还是别的无关。
                        //
                        // toList() 每次重组拷贝一份，但任务数只有个位数，代价可忽略；
                        // 换来的是组合过程读到的是一份不会变的快照，从根上消除越界。
                        val children = item.taskGroup.childList.toList()
                        LazyColumn() {
                            itemsIndexed(children) { index, task ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {

                                    Box(modifier = Modifier.size(48.dp), Alignment.Center) {
                                        Text(
                                            text = "${index + 1}",
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                    }

                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(8.dp)
                                    ) {
                                        Text(
                                            text = task.name,
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                        Text(
                                            text = task.desc ?: "",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                    IconButton(onClick = { task.cancel() }) {
                                        MyIcon(
                                            imageVector = Icons.Default.Clear,
                                            contentDescription = "clear"
                                        )
                                    }
                                }
                            }
                        }
                    }

                }


            }

        }
    }
}

