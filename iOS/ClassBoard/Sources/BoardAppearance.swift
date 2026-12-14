// 跨页面共享颜色、字号、按压效果与布局。外观响应系统设置，不持有班级或网络状态。
import SwiftUI
import UIKit

struct StopDisplayButton: View {
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Label(boardString("退出展示"), systemImage: "stop.fill").font(.subheadline.weight(.semibold))
                .lineLimit(1).minimumScaleFactor(0.75)
                .frame(minWidth: 82, minHeight: 44)
        }
        .buttonStyle(StopDisplayPressStyle())
        .accessibilityHint(boardString("关闭白板当前的全屏展示"))
    }
}

struct StopDisplayPressStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func makeBody(configuration: Configuration) -> some View {
        let shape = RoundedRectangle(cornerRadius: 12)
        let pressed = enabled && configuration.isPressed
        configuration.label
            .foregroundStyle(Color.white)
            .padding(.horizontal, 8)
            .background(pressed ? Color(red: 0.45, green: 0.08, blue: 0.13) :
                            Color(red: 0.67, green: 0.12, blue: 0.21), in: shape)
            .overlay { shape.strokeBorder(Color.white.opacity(pressed ? 0.34 : 0.20)) }
            .shadow(color: Color(red: 0.36, green: 0.06, blue: 0.11).opacity(pressed ? 0.1 : 0.25),
                    radius: pressed ? 1 : 3, y: pressed ? 0 : 2)
            .scaleEffect(pressed && !reduceMotion ? 0.95 : 1)
            .offset(y: pressed && !reduceMotion ? 1 : 0)
            .opacity(enabled ? 1 : 0.55)
            .contentShape(shape)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.13), value: pressed)
            .onChange(of: pressed) { down in
                if down { Task { @MainActor in UIImpactFeedbackGenerator(style: .soft).impactOccurred() } }
            }
    }
}

struct BoardPressStyle: ButtonStyle {
    enum Kind: Equatable { case standard, plain, bordered, prominent, row }
    private let kind: Kind
    @Environment(\.isEnabled) private var enabled
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    init(_ kind: Kind = .standard) { self.kind = kind }

    func makeBody(configuration: Configuration) -> some View {
        let padded = kind == .bordered || kind == .prominent
        let pressed = enabled && configuration.isPressed
        configuration.label
            .foregroundStyle(labelStyle(role: configuration.role))
            .padding(.horizontal, padded ? 12 : kind == .row ? 16 : 0)
            .padding(.vertical, padded || kind == .row ? 4 : 0)
            .frame(maxWidth: kind == .row ? .infinity : nil,
                   minHeight: padded || kind == .row ? 44 : nil,
                   alignment: kind == .row ? .leading : .center)
            .background {
                if padded {
                    let shape = RoundedRectangle(cornerRadius: 14, style: .continuous)
                    shape.fill(.tint).opacity(kind == .prominent ? 1 : pressed ? 0.24 : 0.12)
                    shape.strokeBorder(Color.white.opacity(kind == .prominent ? 0.34 : 0.38))
                    if kind == .prominent && pressed { shape.fill(.black.opacity(0.14)) }
                } else if pressed {
                    Rectangle().fill(.tint).opacity(0.13)
                }
            }
            .contentShape(Rectangle())
            .scaleEffect(pressed && !reduceMotion && kind != .row ? 0.95 : 1)
            .offset(y: pressed && !reduceMotion ? 1 : 0)
            .opacity(enabled ? (pressed && !padded ? 0.82 : 1) : 0.48)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.12), value: pressed)
            .onChange(of: pressed) { down in
                if down { Task { @MainActor in UIImpactFeedbackGenerator(style: .soft).impactOccurred() } }
            }
    }

    private func labelStyle(role: ButtonRole?) -> AnyShapeStyle {
        if kind == .prominent { return AnyShapeStyle(Color.white) }
        if role == .destructive { return AnyShapeStyle(Color.red) }
        if kind == .plain { return AnyShapeStyle(.primary as HierarchicalShapeStyle) }
        return AnyShapeStyle(.tint as TintShapeStyle)
    }
}

struct BoardRowButton<Title: View>: View {
    let role: ButtonRole?
    let action: () -> Void
    let title: Title

    init(role: ButtonRole? = nil, action: @escaping () -> Void, @ViewBuilder label: () -> Title) {
        self.role = role
        self.action = action
        title = label()
    }

    var body: some View {
        Button(role: role, action: action) { title }
            .buttonStyle(BoardPressStyle(.row))
            .listRowInsets(EdgeInsets())
    }
}

extension BoardRowButton where Title == Text {
    init(_ title: String, role: ButtonRole? = nil, action: @escaping () -> Void) {
        self.init(role: role, action: action) { Text(title) }
    }
}

enum BoardColorFamily: String, CaseIterable, Identifiable {
    case ocean, pine, iris, clay
    var id: String { rawValue }
    var title: String {
        switch self {
        case .ocean: return boardString("海蓝")
        case .pine: return boardString("松绿")
        case .iris: return boardString("鸢尾紫")
        case .clay: return boardString("陶棕")
        }
    }
    var action: Color {
        switch self {
        case .ocean: return Color(red: 0.09, green: 0.35, blue: 0.55)
        case .pine: return Color(red: 0.08, green: 0.38, blue: 0.31)
        case .iris: return Color(red: 0.37, green: 0.26, blue: 0.58)
        case .clay: return Color(red: 0.52, green: 0.29, blue: 0.17)
        }
    }
    var highlight: Color {
        switch self {
        case .ocean: return Color(red: 0.42, green: 0.73, blue: 0.97)
        case .pine: return Color(red: 0.39, green: 0.80, blue: 0.66)
        case .iris: return Color(red: 0.74, green: 0.65, blue: 0.96)
        case .clay: return Color(red: 0.94, green: 0.67, blue: 0.48)
        }
    }
    func tint(_ scheme: ColorScheme) -> Color { scheme == .dark ? highlight : action }
}

enum BoardTextTone: String, CaseIterable, Identifiable {
    case system, graphite, navy, sepia
    var id: String { rawValue }
    var title: String {
        switch self {
        case .system: return boardString("系统")
        case .graphite: return boardString("石墨灰")
        case .navy: return boardString("墨蓝")
        case .sepia: return boardString("暖棕")
        }
    }
    func color(_ scheme: ColorScheme) -> Color {
        switch (self, scheme == .dark) {
        case (.system, _): return .primary
        case (.graphite, false): return Color(red: 0.18, green: 0.21, blue: 0.24)
        case (.graphite, true): return Color(red: 0.85, green: 0.88, blue: 0.91)
        case (.navy, false): return Color(red: 0.12, green: 0.23, blue: 0.37)
        case (.navy, true): return Color(red: 0.80, green: 0.87, blue: 0.99)
        case (.sepia, false): return Color(red: 0.32, green: 0.22, blue: 0.16)
        case (.sepia, true): return Color(red: 0.96, green: 0.86, blue: 0.74)
        }
    }
}

struct BoardFamilyKey: EnvironmentKey {
    static let defaultValue = BoardColorFamily.ocean
}
extension EnvironmentValues {
    var boardFamily: BoardColorFamily {
        get { self[BoardFamilyKey.self] }
        set { self[BoardFamilyKey.self] = newValue }
    }
}

enum BoardTypography {
    static let body = Font.custom("ClassBoardSans-Regular", size: 17, relativeTo: .body)
    static let headline = Font.custom("ClassBoardSans-Bold", size: 17, relativeTo: .headline)
    static let title = Font.custom("ClassBoardSans-Bold", size: 24, relativeTo: .title2)
}

struct BoardAppearance: ViewModifier {
    @Environment(\.dynamicTypeSize) private var systemSize
    @Environment(\.colorScheme) private var inheritedScheme
    @AppStorage("appearance.family") private var family = BoardColorFamily.ocean
    @AppStorage("appearance.textTone") private var textTone = BoardTextTone.system
    @AppStorage(BoardLanguage.storageKey) private var language = BoardLanguage.system
    @AppStorage("appearance.theme") private var appearance = "system"
    @AppStorage("appearance.font") private var fontSize = "system"

    var scheme: ColorScheme? {
        appearance == "dark" ? .dark : appearance == "light" ? .light : nil
    }

    func body(content: Content) -> some View {
        content
            .environment(\.boardFamily, family)
            .environment(\.locale, Locale(identifier: language.resourceCode))
            .tint(family.tint(scheme ?? inheritedScheme))
            .font(BoardTypography.body)
            .foregroundStyle(textTone.color(scheme ?? inheritedScheme))
            .buttonStyle(BoardPressStyle())
            .preferredColorScheme(scheme)
            .dynamicTypeSize(fontSize == "large" ? max(systemSize, .xxLarge) :
                             fontSize == "larger" ? max(systemSize, .xxxLarge) : systemSize)
    }
}

enum BoardPalette {
    static let mediaBar = Color(red: 0.10, green: 0.15, blue: 0.19)
    static let recording = Color(red: 0.68, green: 0.13, blue: 0.20)
    static let active = Color(red: 0.08, green: 0.43, blue: 0.31)
    static let surface = Color(uiColor: .secondarySystemGroupedBackground)
}

struct BoardBackdrop: View {
    @Environment(\.boardFamily) private var boardFamily
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    var body: some View {
        ZStack {
            Color(uiColor: .systemGroupedBackground)
            if !reduceTransparency {
                let strength = scheme == .dark ? 0.22 : 0.30
                RadialGradient(colors: [boardFamily.highlight.opacity(strength), .clear],
                               center: .topLeading, startRadius: 0, endRadius: 370)
                RadialGradient(colors: [Color(red: 0.94, green: 0.72, blue: 0.52).opacity(strength * 0.65), .clear],
                               center: .topTrailing, startRadius: 0, endRadius: 330)
                RadialGradient(colors: [Color(red: 0.48, green: 0.76, blue: 0.66).opacity(strength * 0.64), .clear],
                               center: .bottomLeading, startRadius: 0, endRadius: 390)
                RadialGradient(colors: [Color(red: 0.62, green: 0.73, blue: 0.89).opacity(strength * 0.58), .clear],
                               center: .bottomTrailing, startRadius: 0, endRadius: 340)
            }
        }
        .ignoresSafeArea()
        .accessibilityHidden(true)
    }
}

struct BoardGlassSurface: View {
    var radius: CGFloat = 18
    var accented = false
    @Environment(\.boardFamily) private var boardFamily
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        shape.fill(reduceTransparency ? AnyShapeStyle(BoardPalette.surface) : AnyShapeStyle(Material.thin))
            .overlay {
                if !reduceTransparency {
                    shape.fill(LinearGradient(colors: [.clear, boardFamily.highlight.opacity(accented ? 0.16 : 0.06)],
                                             startPoint: .topLeading, endPoint: .bottomTrailing))
                }
            }
            .overlay {
                shape.strokeBorder(LinearGradient(colors: [Color.white.opacity(scheme == .dark ? 0.25 : 0.90),
                                                           boardFamily.tint(scheme).opacity(0.16)],
                                                  startPoint: .topLeading, endPoint: .bottomTrailing), lineWidth: 1)
            }
            .shadow(color: boardFamily.action.opacity(reduceTransparency ? 0 : accented ? 0.15 : 0.065),
                    radius: accented ? 16 : 8, y: accented ? 7 : 4)
            .accessibilityHidden(true)
    }
}

struct BoardActionBar: View {
    var body: some View {
        BoardGlassSurface(radius: 17)
            .padding(.horizontal, 8)
            .padding(.vertical, 2)
    }
}

struct BoardBar: ViewModifier {
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    func body(content: Content) -> some View {
        let surface = reduceTransparency ? AnyShapeStyle(BoardPalette.surface) : AnyShapeStyle(Material.regular)
        content.toolbarBackground(surface, for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
    }
}

struct ClassroomTabEntrance: ViewModifier {
    let isSelected: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var revealed = false

    func body(content: Content) -> some View {
        content
            .scaleEffect(reduceMotion || revealed ? 1 : 0.986, anchor: .top)
            .opacity(reduceMotion || revealed ? 1 : 0.88)
            .onAppear { updateEntrance() }
            .onChange(of: isSelected) { _ in updateEntrance() }
            .onDisappear { revealed = false }
    }

    private func updateEntrance() {
        withAnimation(isSelected && !reduceMotion ? .timingCurve(0.22, 1, 0.36, 1, duration: 0.20) : nil) {
            revealed = isSelected
        }
    }
}

extension View {
    func boardForm() -> some View {
        scrollContentBackground(.hidden).background { BoardBackdrop() }
    }

    func boardBar() -> some View {
        modifier(BoardBar())
    }
}
