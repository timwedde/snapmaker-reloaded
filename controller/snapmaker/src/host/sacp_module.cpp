#include "sacp_module.h"
#include "../common/debug.h"

HostSACPModuleCAN host_can_cfg(link_can_cfg, SACP_VER_0);


err_code_t HostSACPModule::register_callback(uint8_t cmd_id, void *obj, sacp_module_callback cb) {
  // if (!obj || !cb)
  //   return E_PARAM;

  // Change by 747
  if (!cb)
    return E_PARAM;

  int i = 0;
  for (; i < handles_max; i++) {
    if (handles[i].cmd_id == cmd_id) {
      LOG_W("register cb for existed cmd: 0x%x\n", cmd_id);
      handles[i].obj = obj;
      handles[i].cb = cb;
      return E_SUCCESS;
    }

    // change by 747
    // if (!handles[i].obj) {
    if (!handles[i].cb) {
      // handles[i].cmd_id = cmd_id;
      // handles[i].obj = obj;
      // handles[i].cb = cb;
      // handles_max++;
      break;
    }
  }

  if (i < SACP_MODULE_HANDLE_MAX) {
    LOG_I("register cb for cmd of CAN cfg: 0x%x\n", cmd_id);
    handles[i].cmd_id = cmd_id;
    handles[i].obj = obj;
    handles[i].cb = cb;
    handles_max++;
    return E_SUCCESS;
  }
  else
    return E_NO_RESRC;
}


err_code_t HostSACPModule::send_sync(sacp_module_message_t *message, uint8_t *out, uint16_t *out_len, uint32_t timeout, uint8_t retry) {
  int node_index  = 0;
  size_t recv_len = 0;
  err_code_t ret  = E_SUCCESS;

  if (!message || !out || !out_len) {
    LOG_I("invalid param!\n");
    return E_PARAM;
  }

  if (xSemaphoreTake(waiting_lock, pdMS_TO_TICKS(timeout)) != pdPASS) {
    LOG_E("cannot get lock of waiting node for cmd: 0x%x!\n", message->cmd_id);
    return E_NO_RESRC;
  }

  for (; node_index < SACP_MODULE_WAITING_NODE_MAX; node_index++) {
    if (waiting_nodes[node_index].status == SACP_WAITING_NODE_STA_IDLE) {
      waiting_nodes[node_index].status = SACP_WAITING_NODE_STA_INUSE_V0_LEGACY;
      waiting_nodes[node_index].cmd_id = message->cmd_id + 1;
      waiting_nodes[node_index].source = LINK_CAN_COMBINE_CH_ID(message->ch, message->peer);
      xMessageBufferReset(waiting_nodes[node_index].queue);
      break;
    }
  }
  xSemaphoreGive(waiting_lock);

  if (node_index >= SACP_MODULE_WAITING_NODE_MAX) {
    // node waiting for us
    LOG_E("no avail waiting node for cmd: 0x%x!\n", message->cmd_id);
    return E_NO_RESRC;
  }


  for (; retry > 0; retry--) {
    if ((ret = send(message)) != E_SUCCESS) {
      LOG_I("send sync failed\n");
      vTaskDelay(pdMS_TO_TICKS(timeout>>1));
      continue;
    }

    recv_len = xMessageBufferReceive(waiting_nodes[node_index].queue, out, *out_len, pdMS_TO_TICKS(timeout));
    if (recv_len < 1) {
      ret = E_EXE_TIMEOUT;
      continue;
    }

    if (out[0] != message->cmd_id+1) {
      LOG_E("ACK[%u] is not of CMD[%u]\n", out[0], message->cmd_id+1);
      continue;
    }
    else {
      *out_len = recv_len;
      break;
    }
  }

  xSemaphoreTake(waiting_lock, portMAX_DELAY);
  waiting_nodes[node_index].status = SACP_WAITING_NODE_STA_IDLE;
  xSemaphoreGive(waiting_lock);
  return ret;
}

// Reloaded 2026-12-28: A command number alone cannot identify the responding
// module. Keep interleaved SACP streams separate until their checksums pass.
void HostSACPModule::handle_receive() {
  LinkCANExtData::Frame frame;
  for (;;) {
    vPortEnterCritical();
    const bool received = recv_buffer.remove_one(frame);
    vPortExitCritical();
    if (!received) return;

    Partial *part = nullptr;
    for (auto &candidate : partials) {
      if (candidate.used && candidate.source == frame.source) {
        part = &candidate;
        break;
      }
      if (!candidate.used) part = &candidate;
    }
    if (!part) {
      // Abandoned messages must not permanently occupy all receive slots.
      part = &partials[next_partial];
      next_partial = (next_partial + 1) % SACP_MODULE_WAITING_NODE_MAX;
      part->used = 0;
    }
    part->source = frame.source;
    auto *bytes = part->bytes;
    auto &used = part->used;
    for (uint8_t i = 0; i < frame.length; ++i) {
      bytes[used++] = frame.data[i];
      while (used) {
        if (bytes[0] == SACP_FRAME_SOF_1 && (used == 1 || bytes[1] == SACP_FRAME_SOF_2)) {
          if (used < SACP_V0_NON_PAYPLOAD_SIZE) break;
          const uint16_t length = (bytes[2] << 8) | bytes[3];
          if (length && length <= sizeof(part->bytes) - SACP_V0_NON_PAYPLOAD_SIZE &&
              bytes[5] == (bytes[2] ^ bytes[3])) {
            const uint16_t total = SACP_V0_NON_PAYPLOAD_SIZE + length;
            if (used < total) break;
            auto *payload = bytes + SACP_V0_FRAME_INDEX_EVENT_ID;
            if (calculate_checksum(payload, length) == ((bytes[6] << 8) | bytes[7])) {
              dispatch(frame.source, payload, length);
              used -= total;
              memmove(bytes, bytes + total, used);
              continue;
            }
          }
        }
        // Resynchronize after a lost fragment without discarding the next header.
        --used;
        memmove(bytes, bytes + 1, used);
      }
    }
  }
}

void HostSACPModule::dispatch(uint32_t source, uint8_t *payload, uint16_t length) {
  // Keep the slot locked until delivery so a timeout cannot reassign its queue.
  xSemaphoreTake(waiting_lock, portMAX_DELAY);
  for (auto &node : waiting_nodes) {
    if (node.status == SACP_WAITING_NODE_STA_INUSE_V0_LEGACY &&
        node.source == source && node.cmd_id == payload[0]) {
      xMessageBufferSend(node.queue, payload, length, 0);
      xSemaphoreGive(waiting_lock);
      return;
    }
  }
  xSemaphoreGive(waiting_lock);

  // Reuse the consumed header for the address of an unsolicited event.
  auto *event = payload - sizeof(source);
  memcpy(event, &source, sizeof(source));
  if (xMessageBufferSend(event_queue, event, length + sizeof(source), 0))
    xTaskNotify(event_task, NOTIFY_EVENT_CAN_CFG, eSetBits);
}

void HostSACPModule::handle_events() {
  uint8_t buffer[SACP_MODULE_EVENT_QUEUE_SIZE];
  size_t len;
  while ((len = xMessageBufferReceive(event_queue, buffer, sizeof(buffer), 0)) != 0) {
    uint32_t source;
    if (len <= sizeof(source)) continue;
    memcpy(&source, buffer, sizeof(source));
    sacp_module_message_t message;
    message.peer = source & ~LINK_CAN_CH_MASK;
    message.ch = LINK_CAN_GET_CH_FROM_MAC(source);
    message.cmd_id = buffer[sizeof(source)];
    message.data = buffer + sizeof(source) + 1;
    message.length = len - sizeof(source) - 1;
    for (int i = 0; i < handles_max; ++i) {
      if (handles[i].cmd_id == message.cmd_id)
        handles[i].cb(handles[i].obj, &message);
    }
  }
}

err_code_t HostSACPModuleCAN::init(TaskHandle_t ev_task, SemaphoreHandle_t recv_signal) {
  using Frame = LinkCANExtData::Frame;
  auto *buffer = static_cast<Frame *>(pvPortMalloc(sizeof(Frame) * SACP_MODULE_RECV_QUEUE_SIZE));
  if (!buffer) return E_NO_RESRC;
  recv_buffer.init(buffer, SACP_MODULE_RECV_QUEUE_SIZE);

  event_queue = xMessageBufferCreate(SACP_MODULE_EVENT_QUEUE_SIZE);
  configASSERT(event_queue);

  for (int i = 0 ; i < SACP_MODULE_WAITING_NODE_MAX; i++) {
    waiting_nodes[i].status = SACP_WAITING_NODE_STA_IDLE;
    waiting_nodes[i].queue = xMessageBufferCreate(SACP_MODULE_EVENT_QUEUE_SIZE);
    configASSERT(waiting_nodes[i].queue);
  }

  waiting_lock = xSemaphoreCreateMutex();
  configASSERT(waiting_lock);

  link.init(recv_signal, &recv_buffer);

  event_task = ev_task;

  return E_SUCCESS;
}


err_code_t HostSACPModuleCAN::send(sacp_module_message_t *message) {
  uint8_t    buffer[SACP_MODULE_EVENT_QUEUE_SIZE];
  uint16_t   length = SACP_MODULE_EVENT_QUEUE_SIZE;
  err_code_t ret;

  // package the data into a PDU
  if ((ret = package(message, buffer, &length)) != E_SUCCESS) {
    LOG_E("failed to package sacp module cmd: %x!\n", message->cmd_id);
    return ret;
  }

  ret = link.write((LinkCANChannel)message->ch, message->peer, buffer, length);
  if (ret != E_SUCCESS) {
    LOG_E("failed to send sacp module cmd: %x!\n", message->cmd_id);
  }

  // write to link
  return ret;
}


err_code_t HostSACPModuleUART::init(TaskHandle_t event_task, EventGroupHandle_t recv_event) {
  // we can change the trigger level laster by xStreamBufferSetTriggerLevel()
  // recv_queue = xStreamBufferCreate(SACP_MODULE_RECV_QUEUE_SIZE, 12);
  // configASSERT(recv_queue);

  // TODO: init link

  return E_SUCCESS;
}


err_code_t HostSACPModuleUART::send(sacp_module_message_t *in) {
  return E_SUCCESS;
}

