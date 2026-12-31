//! In-memory selection and shortcuts for the active RSS workspace.
use super::{Library, Reader, Ui};
use egui::{Event, Key, Modifiers};

#[derive(Default)]
pub(super) struct Cursor {
    key: String,
    pub(super) slot: usize,
    pub(super) reveal: bool,
    pub(super) offset: f32,
}

impl Cursor {
    pub(super) fn select(&mut self, key: &str, slot: usize, reveal: bool) {
        if self.key != key {
            self.key = key.to_owned();
            self.reveal = true;
        }
        self.slot = slot;
        self.reveal |= reveal;
    }

    pub(super) fn position(&self, data: &Library, indices: &[usize]) -> Option<usize> {
        let last = indices.len().checked_sub(1)?;
        let key = if self.key.is_empty() {
            &data.last
        } else {
            &self.key
        };
        if !key.is_empty() {
            if let Some(i) = indices.iter().position(|&i| data.entries[i].key == *key) {
                return Some(i);
            }
        }
        if self.key.is_empty() {
            return Some(0);
        }
        // Opening an unread article may remove it from the live filter. Use
        // the next result in library order, or its predecessor at the end.
        let next = data
            .entries
            .iter()
            .position(|e| e.key == self.key)
            .map(|row| indices.partition_point(|&i| i < row))
            .unwrap_or(self.slot);
        Some(next.min(last))
    }

    pub(super) fn reveal_row(&self, position: usize, height: f32, gap: f32, viewport: f32) -> f32 {
        let top = position as f32 * (height + gap);
        let bottom = top + height;
        // Keep the list still while the target is visible, even after a
        // round-trip through a narrow or focused reader.
        self.offset
            .clamp((bottom - viewport.max(height)).max(0.), top)
    }
}

#[derive(Clone, Copy, Default, PartialEq, Eq, Debug)]
pub(super) enum Shortcut {
    #[default]
    None,
    Preview(isize),
    Open,
    Turn(i8),
    Jump(isize),
    Find,
}

fn binding(reading: bool, key: Key, modifiers: Modifiers, repeat: bool) -> Shortcut {
    use Shortcut::*;
    if modifiers.command && !modifiers.alt && !modifiers.shift && key == Key::F {
        return Find;
    }
    if reading && modifiers == Modifiers::ALT {
        return match key {
            Key::ArrowDown => Jump(1),
            Key::ArrowUp => Jump(-1),
            _ => None,
        };
    }
    if reading && key == Key::Space && modifiers == Modifiers::SHIFT {
        return Turn(-1);
    }
    if !modifiers.is_none() {
        return None;
    }
    match (reading, key) {
        (false, Key::J | Key::ArrowDown) => Preview(1),
        (false, Key::K | Key::ArrowUp) => Preview(-1),
        (false, Key::Enter) if !repeat => Open,
        (true, Key::Space | Key::PageDown) => Turn(1),
        (true, Key::PageUp) => Turn(-1),
        _ => None,
    }
}

// Read the frame once, before any editor can surrender focus on Enter.
// Esc and Alt+Left stay with the shell's normal popup and back handling.
pub(super) fn shortcut(ui: &Ui, reader: Option<&Reader>) -> Shortcut {
    let ctx = ui.ctx();
    if !ui.is_enabled()
        || ctx.wants_keyboard_input()
        || ctx.is_context_menu_open()
        || ctx.dragged_id().is_some()
        || reader.is_some_and(|r| r.focus.is_some() || r.focus_find)
        || ctx.memory(|m| {
            m.any_popup_open()
                || m.top_modal_layer().is_some()
                || m.layer_ids()
                    .any(|id| id.order == egui::Order::Foreground && m.areas().is_visible(&id))
        })
    {
        return Shortcut::None;
    }
    ctx.input_mut(|i| {
        if !i.focused || i.pointer.any_down() || i.events.iter().any(|e| matches!(e, Event::Ime(_)))
        {
            return Shortcut::None;
        }
        let key = i.events.iter().find_map(|event| {
            let Event::Key {
                key,
                modifiers,
                pressed: true,
                repeat,
                ..
            } = event
            else {
                return None;
            };
            let action = binding(reader.is_some(), *key, *modifiers, *repeat);
            (action != Shortcut::None).then_some((*key, *modifiers, action))
        });
        if let Some((key, modifiers, action)) = key {
            if i.consume_key(modifiers, key) {
                return action;
            }
        }
        Shortcut::None
    })
}

#[cfg(test)]
mod tests {
    use super::super::Entry;
    use super::*;

    #[test]
    fn shortcuts_do_not_confuse_browsing_with_reading_or_shell_commands() {
        let plain = Modifiers::NONE;
        assert_eq!(binding(false, Key::J, plain, true), Shortcut::Preview(1));
        assert_eq!(
            binding(false, Key::ArrowUp, plain, false),
            Shortcut::Preview(-1)
        );
        assert_eq!(binding(false, Key::Enter, plain, true), Shortcut::None);
        assert_eq!(
            binding(false, Key::K, Modifiers::COMMAND, false),
            Shortcut::None
        );
        assert_eq!(
            binding(false, Key::ArrowDown, Modifiers::ALT, false),
            Shortcut::None
        );
        assert_eq!(binding(true, Key::J, plain, false), Shortcut::None);
        assert_eq!(
            binding(true, Key::ArrowDown, Modifiers::ALT, false),
            Shortcut::Jump(1)
        );
        assert_eq!(binding(true, Key::Space, plain, false), Shortcut::Turn(1));
        assert_eq!(
            binding(true, Key::Space, Modifiers::SHIFT, false),
            Shortcut::Turn(-1)
        );
        assert_eq!(binding(true, Key::Escape, plain, false), Shortcut::None);
    }

    #[test]
    fn selection_follows_the_key_and_falls_back_in_filtered_order() {
        let mut data = Library {
            entries: ["new", "a", "b", "c", "d"]
                .into_iter()
                .map(|key| Entry {
                    key: key.to_owned(),
                    ..Default::default()
                })
                .collect(),
            ..Default::default()
        };
        let mut cursor = Cursor::default();
        cursor.select("b", 1, true);
        assert_eq!(cursor.position(&data, &[0, 1, 2, 3, 4]), Some(2));
        assert_eq!(cursor.position(&data, &[0, 1, 4]), Some(2));
        assert_eq!(cursor.position(&data, &[0, 1]), Some(1));
        assert_eq!(cursor.position(&data, &[]), None);
        data.entries.remove(2);
        assert_eq!(cursor.position(&data, &[0, 2, 3]), Some(1));
        cursor.offset = 120.;
        assert_eq!(cursor.reveal_row(2, 98., 2., 300.), 120.);
        assert_eq!(cursor.reveal_row(0, 98., 2., 300.), 0.);
        assert_eq!(cursor.reveal_row(42, 98., 2., 300.), 3998.);
    }
}
