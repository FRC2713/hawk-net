import ActivityKit
import SwiftUI
import WidgetKit

@main struct StatusWidget: Widget {
  var body: some WidgetConfiguration {
    ActivityConfiguration(for: Competition.self) { context in
      VStack(alignment: .leading, spacing: 6) {
        Text("HAWKNET RELAY").font(.custom("Barlow-BoldItalic", size: 20))
        Text(
          "\(context.state.records) Records · \(context.state.nearby) nearby · \(context.state.syncs) syncs"
        )
        .font(.custom("OpenSans-Regular", size: 15))
      }.frame(maxWidth: .infinity, alignment: .leading).padding()
    } dynamicIsland: { context in
      DynamicIsland {
        DynamicIslandExpandedRegion(.leading) {
          Text("HAWKNET").font(.custom("Barlow-BoldItalic", size: 18))
        }
        DynamicIslandExpandedRegion(.trailing) { Text("\(context.state.records) Records") }
        DynamicIslandExpandedRegion(.bottom) {
          Text("\(context.state.nearby) nearby · \(context.state.syncs) syncs")
        }
      } compactLeading: {
        Image(systemName: "antenna.radiowaves.left.and.right")
      } compactTrailing: {
        Text("\(context.state.records)")
      } minimal: {
        Image(systemName: "antenna.radiowaves.left.and.right")
      }
    }
  }
}
